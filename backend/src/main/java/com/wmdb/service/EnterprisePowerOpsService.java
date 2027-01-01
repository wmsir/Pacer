package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.SQLOrderingSpecification;
import com.alibaba.druid.sql.ast.SQLSetQuantifier;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.*;
import com.alibaba.druid.sql.ast.statement.*;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DataMaskingRuleMapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.PartitionLifecyclePolicyMapper;
import com.wmdb.mapper.SensitiveScanFindingMapper;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.DbInstance;
import com.wmdb.model.PartitionLifecyclePolicy;
import com.wmdb.model.SensitiveScanFinding;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SysUser;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.rollback.SqlLiteral;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 企业级数据库高阶运维与数据安全核心服务（7 大旗舰能力）
 * <ol>
 *   <li>行级时间点闪回与误删改逆向回滚（Binlog 行级解析 / 审计前后镜像 / AS OF TIMESTAMP）</li>
 *   <li>全库敏感字段自动扫描发现与一键配置动态脱敏（语义 + 低负载采样正则与 Luhn/身份证校验）</li>
 *   <li>跨实例异构联邦 SQL 查询（纯内存关系执行引擎：Hash Join / WHERE / GROUP BY / ORDER BY / LIMIT）</li>
 *   <li>分区表全生命周期自动预建与过期清理 + 每日定时巡检</li>
 *   <li>数据质量剖析与列级 Top-10 直方图</li>
 *   <li>锁等待阻塞血缘树与死锁环路自动解析</li>
 *   <li>多方言异构数据库迁移兼容性评估与自动改写</li>
 * </ol>
 */
@Slf4j
@Service
public class EnterprisePowerOpsService {

    public static final int MAX_FEDERATED_SOURCE_ROWS = 3000;
    public static final int MAX_FEDERATED_SOURCES = 8;
    public static final int MAX_JOIN_INTERMEDIATE_ROWS = 50_000;
    private static final int PROBE_TIMEOUT_SEC = 15;
    private static final int DEFAULT_PROFILE_SAMPLE_LIMIT = 1000;
    private static final int MAX_PROFILE_SAMPLE_LIMIT = 5000;
    private static final int SENSITIVE_SAMPLE_ROWS = 30;
    private static final int SENSITIVE_MAX_TABLES = 60;

    public static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");
    private static final Pattern SAFE_TIMESTAMP = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,6})?$");
    private static final Pattern SAFE_PHONE_SAMPLE = Pattern.compile("^(?:\\+?86[-\\s]?)?1[3-9]\\d{9}$");
    private static final Pattern SAFE_ID_CARD_SAMPLE = Pattern.compile("^[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx]$");
    private static final Pattern SAFE_BANK_CARD_SAMPLE = Pattern.compile("^\\d{13,19}$");
    private static final Pattern SAFE_EMAIL_SAMPLE = Pattern.compile("^[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,128}\\.[A-Za-z]{2,12}$");
    private static final Pattern SAFE_CN_NAME_SAMPLE = Pattern.compile("^[\\u4e00-\\u9fa5]{2,4}$");
    private static final Pattern SAFE_ADDRESS_SAMPLE = Pattern.compile(".*[省市区县].*[路街道号弄巷栋室村镇小区大厦].*");
    private static final Pattern SAFE_TOKEN_SAMPLE = Pattern.compile("^(?:eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}|sk-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16}|[A-Fa-f0-9]{32,64})$");

    private static final DateTimeFormatter FMT_YYYYMMDD = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter FMT_YYYYMM = DateTimeFormatter.ofPattern("yyyyMM");
    private static final DateTimeFormatter FMT_ISO_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final DbInstanceService dbInstanceService;
    private final DbInstanceMapper dbInstanceMapper;
    private final TargetDataSourceManager targetDataSourceManager;
    private final PartitionLifecyclePolicyMapper partitionPolicyMapper;
    private final SensitiveScanFindingMapper sensitiveFindingMapper;
    private final DataMaskingRuleMapper dataMaskingRuleMapper;
    private final DataMaskingRuleService dataMaskingRuleService;
    private final MaskingEngine maskingEngine;
    private final SensitiveRowBudgetService sensitiveRowBudgetService;
    private final TicketService ticketService;

    @Autowired
    public EnterprisePowerOpsService(
            DbInstanceService dbInstanceService,
            DbInstanceMapper dbInstanceMapper,
            TargetDataSourceManager targetDataSourceManager,
            PartitionLifecyclePolicyMapper partitionPolicyMapper,
            SensitiveScanFindingMapper sensitiveFindingMapper,
            DataMaskingRuleMapper dataMaskingRuleMapper,
            @Autowired(required = false) DataMaskingRuleService dataMaskingRuleService,
            @Autowired(required = false) MaskingEngine maskingEngine,
            @Autowired(required = false) SensitiveRowBudgetService sensitiveRowBudgetService,
            @Autowired(required = false) TicketService ticketService) {
        this.dbInstanceService = dbInstanceService;
        this.dbInstanceMapper = dbInstanceMapper;
        this.targetDataSourceManager = targetDataSourceManager;
        this.partitionPolicyMapper = partitionPolicyMapper;
        this.sensitiveFindingMapper = sensitiveFindingMapper;
        this.dataMaskingRuleMapper = dataMaskingRuleMapper;
        this.dataMaskingRuleService = dataMaskingRuleService;
        this.maskingEngine = maskingEngine != null ? maskingEngine : new MaskingEngine();
        this.sensitiveRowBudgetService = sensitiveRowBudgetService;
        this.ticketService = ticketService;
    }

    // =========================================================================
    // 公共校验与工具方法
    // =========================================================================

    public static String validateIdentifier(String value, String fieldLabel) {
        if (value == null || value.trim().isEmpty()) {
            throw new BusinessException("A0400", fieldLabel + "不能为空");
        }
        String trimmed = value.trim();
        if (!SAFE_IDENTIFIER.matcher(trimmed).matches()) {
            throw new BusinessException("A0400", "非法" + fieldLabel + "标识符【" + trimmed + "】：仅支持字母、数字、下划线与 $，长度 1~64");
        }
        return trimmed;
    }

    public static String validateOptionalIdentifier(String value, String fieldLabel) {
        if (value == null || value.trim().isEmpty()) {
            return "";
        }
        return validateIdentifier(value, fieldLabel);
    }

    private String resolveTenantId(SysUser user) {
        if (user != null && user.getTenantId() != null && !user.getTenantId().isBlank()) {
            return user.getTenantId().trim();
        }
        return TenantContextHolder.getTenantId();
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
        validateIdentifier(ident, "对象标识符");
        return dialect == SqlDialect.MYSQL ? ("`" + ident + "`") : ("\"" + ident + "\"");
    }

    private static String qualifyTable(String dbName, String tableName, SqlDialect dialect) {
        String safeTable = validateIdentifier(tableName, "表名");
        if (dbName != null && !dbName.trim().isEmpty()) {
            String safeDb = validateIdentifier(dbName, "库名");
            return quoteIdent(safeDb, dialect) + "." + quoteIdent(safeTable, dialect);
        }
        return quoteIdent(safeTable, dialect);
    }

    // =========================================================================
    // Flagship #1 — 行级时间点闪回与误删改逆向回滚
    // =========================================================================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FlashbackPreviewRequest {
        private Long instanceId;
        private String dbName;
        private String tableName;
        /** AUTO | BINLOG | AUDIT_IMAGE | AS_OF_TIMESTAMP */
        private String mode;
        private String dialect;
        private String binlogText;
        private List<String> columnNames;
        private List<Map<String, Object>> beforeRows;
        private List<Map<String, Object>> afterRows;
        private String operationType;
        private List<String> primaryKeyColumns;
        private String targetTimestamp;
        private String whereClause;
        private Integer maxRows;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FlashbackTicketRequest {
        private Long instanceId;
        private String dbName;
        private String reason;
        private String undoSql;
        private Boolean autoSubmit;
        private Integer expectedRows;
    }

    public Map<String, Object> previewFlashback(SysUser user, FlashbackPreviewRequest req) {
        if (req == null) {
            throw new BusinessException("A0400", "闪回预览请求参数不能为空");
        }
        DbInstance instance = null;
        String dialect = (req.getDialect() != null && !req.getDialect().isBlank())
                ? req.getDialect().trim().toLowerCase(Locale.ROOT)
                : "mysql";
        if (req.getInstanceId() != null) {
            instance = dbInstanceService.requireInstanceAccess(req.getInstanceId(), user);
            if (req.getDialect() == null || req.getDialect().isBlank()) {
                dialect = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
            }
        }

        String dbName = validateOptionalIdentifier(req.getDbName(), "数据库名");
        if (dbName.isEmpty() && instance != null && instance.getDatabaseName() != null) {
            dbName = validateOptionalIdentifier(instance.getDatabaseName(), "数据库名");
        }
        String tableName = validateOptionalIdentifier(req.getTableName(), "表名");
        String mode = (req.getMode() != null && !req.getMode().isBlank())
                ? req.getMode().trim().toUpperCase(Locale.ROOT)
                : "AUTO";

        if ("AUTO".equals(mode)) {
            if (req.getBinlogText() != null && !req.getBinlogText().isBlank()) {
                mode = "BINLOG";
            } else if ((req.getBeforeRows() != null && !req.getBeforeRows().isEmpty())
                    || (req.getAfterRows() != null && !req.getAfterRows().isEmpty())) {
                mode = "AUDIT_IMAGE";
            } else if (req.getTargetTimestamp() != null && !req.getTargetTimestamp().isBlank()) {
                mode = "AS_OF_TIMESTAMP";
            } else {
                throw new BusinessException("A0400", "请提供 Binlog 行日志片段、审计前后镜像数据或目标闪回时间点");
            }
        }

        return switch (mode) {
            case "BINLOG" -> {
                List<String> colNames = req.getColumnNames();
                if ((colNames == null || colNames.isEmpty()) && instance != null && !dbName.isEmpty() && !tableName.isEmpty()) {
                    colNames = tryFetchTableColumnNames(instance, dbName, tableName);
                }
                Map<String, Object> res = parseRowBinlogToUndo(req.getBinlogText(), dbName, tableName, colNames, dialect);
                res.put("mode", "BINLOG");
                res.put("instanceId", req.getInstanceId());
                yield res;
            }
            case "AUDIT_IMAGE" -> {
                if (tableName.isEmpty()) {
                    throw new BusinessException("A0400", "审计镜像回滚模式必须指定目标表名");
                }
                Map<String, Object> res = buildUndoFromAuditImages(
                        dbName, tableName, req.getOperationType(),
                        req.getBeforeRows(), req.getAfterRows(), req.getPrimaryKeyColumns(), dialect);
                res.put("mode", "AUDIT_IMAGE");
                res.put("instanceId", req.getInstanceId());
                yield res;
            }
            case "AS_OF_TIMESTAMP" -> previewAsOfTimestampFlashback(instance, dbName, tableName, dialect, req);
            default -> throw new BusinessException("A0400", "不支持的闪回解析模式：" + mode);
        };
    }

    /**
     * 纯函数解析 MySQL ROW 格式 Binlog 文本并生成逆向补偿 Undo SQL（自动倒序 LIFO、严格转义防注入）
     */
    public static Map<String, Object> parseRowBinlogToUndo(String binlogText,
                                                           String defaultDb,
                                                           String defaultTable,
                                                           List<String> overrideColumnNames,
                                                           String dialectName) {
        if (binlogText == null || binlogText.isBlank()) {
            throw new BusinessException("A0400", "Binlog 日志文本不能为空");
        }
        SqlDialect dialect = toSqlDialect(dialectName);
        List<String> safeOverrideCols = new ArrayList<>();
        if (overrideColumnNames != null) {
            for (String c : overrideColumnNames) {
                if (c != null && !c.isBlank()) {
                    safeOverrideCols.add(validateIdentifier(c, "列名"));
                }
            }
        }

        Pattern headerPattern = Pattern.compile(
                "^###\\s+(DELETE\\s+FROM|INSERT\\s+INTO|UPDATE)\\s+(?:`?([A-Za-z0-9_$]{1,64})`?\\.)?`?([A-Za-z0-9_$]{1,64})`?\\s*$",
                Pattern.CASE_INSENSITIVE);
        Pattern colValPattern = Pattern.compile("^###\\s+@(\\d+)=(.*)$");

        List<RawBinlogEvent> events = new ArrayList<>();
        RawBinlogEvent current = null;
        String section = "";

        String[] lines = binlogText.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (!line.startsWith("###")) {
                continue;
            }
            Matcher hm = headerPattern.matcher(line);
            if (hm.matches()) {
                if (current != null) {
                    events.add(current);
                }
                String opRaw = hm.group(1).toUpperCase(Locale.ROOT);
                String op = opRaw.startsWith("DELETE") ? "DELETE" : (opRaw.startsWith("INSERT") ? "INSERT" : "UPDATE");
                String db = hm.group(2) != null && !hm.group(2).isBlank() ? validateIdentifier(hm.group(2), "库名") : defaultDb;
                String tbl = validateIdentifier(hm.group(3), "表名");
                current = new RawBinlogEvent(op, db != null ? db : "", tbl);
                section = "";
                continue;
            }
            if (current == null) {
                continue;
            }
            if (line.equalsIgnoreCase("### WHERE")) {
                section = "WHERE";
                continue;
            }
            if (line.equalsIgnoreCase("### SET")) {
                section = "SET";
                continue;
            }
            Matcher cm = colValPattern.matcher(line);
            if (cm.matches()) {
                int colIdx = Integer.parseInt(cm.group(1));
                String rawValExpr = cm.group(2).trim();
                ParsedBinlogValue parsed = parseBinlogColumnValue(rawValExpr, colIdx, safeOverrideCols);
                if ("WHERE".equals(section)) {
                    current.beforeCols.put(parsed.colName, parsed.value);
                } else if ("SET".equals(section)) {
                    current.afterCols.put(parsed.colName, parsed.value);
                }
            }
        }
        if (current != null) {
            events.add(current);
        }

        if (events.isEmpty()) {
            throw new BusinessException("A0400", "未在输入文本中识别到有效的 ROW 格式 Binlog 行变更事件（需包含 ### INSERT/UPDATE/DELETE 及 ### WHERE/SET 段）");
        }

        // 逆序生成补偿 SQL（保证同一主键多次连续变更按 LIFO 顺序无冲突回滚）
        Collections.reverse(events);
        List<Map<String, Object>> diffs = new ArrayList<>(events.size());
        StringBuilder script = new StringBuilder();
        script.append("-- Pacer 时间点闪回逆向补偿脚本（按事件逆序生成，请审阅后通过工单执行）\n");

        int insertUndoCount = 0;
        int updateUndoCount = 0;
        int deleteUndoCount = 0;
        Set<String> affectedTables = new LinkedHashSet<>();

        int seq = 1;
        for (RawBinlogEvent ev : events) {
            String qualified = qualifyTable(ev.db, ev.table, dialect);
            affectedTables.add(ev.db.isEmpty() ? ev.table : (ev.db + "." + ev.table));
            String undoSql;
            List<String> changedCols = new ArrayList<>();

            if ("DELETE".equals(ev.op)) {
                undoSql = buildUndoInsertSql(qualified, ev.beforeCols, dialect);
                insertUndoCount++;
                changedCols.addAll(ev.beforeCols.keySet());
            } else if ("INSERT".equals(ev.op)) {
                undoSql = buildUndoDeleteSql(qualified, ev.afterCols, null, dialect);
                deleteUndoCount++;
                changedCols.addAll(ev.afterCols.keySet());
            } else {
                for (Map.Entry<String, Object> e : ev.beforeCols.entrySet()) {
                    Object afterV = ev.afterCols.get(e.getKey());
                    if (!Objects.equals(e.getValue(), afterV)) {
                        changedCols.add(e.getKey());
                    }
                }
                undoSql = buildUndoUpdateSql(qualified, ev.beforeCols, ev.afterCols, null, dialect);
                updateUndoCount++;
            }

            Map<String, Object> diff = new LinkedHashMap<>();
            diff.put("eventIndex", seq++);
            diff.put("operationType", ev.op);
            diff.put("dbName", ev.db);
            diff.put("tableName", ev.table);
            diff.put("beforeRow", ev.beforeCols);
            diff.put("afterRow", ev.afterCols);
            diff.put("changedColumns", changedCols);
            diff.put("undoSql", undoSql);
            diffs.add(diff);
            script.append(undoSql).append("\n");
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalEvents", diffs.size());
        summary.put("insertUndoCount", insertUndoCount);
        summary.put("updateUndoCount", updateUndoCount);
        summary.put("deleteUndoCount", deleteUndoCount);
        summary.put("affectedTables", new ArrayList<>(affectedTables));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dialect", dialect.name().toLowerCase(Locale.ROOT));
        result.put("diffs", diffs);
        result.put("undoScript", script.toString());
        result.put("summary", summary);
        result.put("probeStatus", "PARSED");
        return result;
    }

    /**
     * 纯函数根据审计前后镜像生成逐行 Diff 与精准补偿 Undo SQL
     */
    public static Map<String, Object> buildUndoFromAuditImages(String dbName,
                                                               String tableName,
                                                               String operationType,
                                                               List<Map<String, Object>> beforeRows,
                                                               List<Map<String, Object>> afterRows,
                                                               List<String> primaryKeyColumns,
                                                               String dialectName) {
        SqlDialect dialect = toSqlDialect(dialectName);
        String qualified = qualifyTable(dbName, tableName, dialect);
        List<Map<String, Object>> before = beforeRows != null ? beforeRows : Collections.emptyList();
        List<Map<String, Object>> after = afterRows != null ? afterRows : Collections.emptyList();
        if (before.isEmpty() && after.isEmpty()) {
            throw new BusinessException("A0400", "审计前后镜像数据不能同时为空");
        }

        String op = (operationType != null && !operationType.isBlank())
                ? operationType.trim().toUpperCase(Locale.ROOT)
                : (!before.isEmpty() && after.isEmpty() ? "DELETE"
                : (before.isEmpty() ? "INSERT" : "UPDATE"));

        List<String> safePkCols = new ArrayList<>();
        if (primaryKeyColumns != null) {
            for (String pk : primaryKeyColumns) {
                if (pk != null && !pk.isBlank()) {
                    safePkCols.add(validateIdentifier(pk, "主键列"));
                }
            }
        }

        List<Map<String, Object>> diffs = new ArrayList<>();
        StringBuilder script = new StringBuilder();
        script.append("-- Pacer 审计镜像逆向补偿脚本\n");
        int insertUndo = 0, updateUndo = 0, deleteUndo = 0;

        if ("DELETE".equals(op)) {
            for (int i = before.size() - 1; i >= 0; i--) {
                Map<String, Object> row = sanitizeRowKeys(before.get(i));
                String undo = buildUndoInsertSql(qualified, row, dialect);
                insertUndo++;
                diffs.add(buildDiffItem(diffs.size() + 1, "DELETE", dbName, tableName, row, Collections.emptyMap(), new ArrayList<>(row.keySet()), undo));
                script.append(undo).append("\n");
            }
        } else if ("INSERT".equals(op)) {
            for (int i = after.size() - 1; i >= 0; i--) {
                Map<String, Object> row = sanitizeRowKeys(after.get(i));
                String undo = buildUndoDeleteSql(qualified, row, safePkCols, dialect);
                deleteUndo++;
                diffs.add(buildDiffItem(diffs.size() + 1, "INSERT", dbName, tableName, Collections.emptyMap(), row, new ArrayList<>(row.keySet()), undo));
                script.append(undo).append("\n");
            }
        } else {
            int max = Math.max(before.size(), after.size());
            for (int i = max - 1; i >= 0; i--) {
                Map<String, Object> b = i < before.size() ? sanitizeRowKeys(before.get(i)) : Collections.emptyMap();
                Map<String, Object> a = i < after.size() ? sanitizeRowKeys(after.get(i)) : Collections.emptyMap();
                if (!b.isEmpty() && a.isEmpty()) {
                    String undo = buildUndoInsertSql(qualified, b, dialect);
                    insertUndo++;
                    diffs.add(buildDiffItem(diffs.size() + 1, "DELETE", dbName, tableName, b, a, new ArrayList<>(b.keySet()), undo));
                    script.append(undo).append("\n");
                } else if (b.isEmpty() && !a.isEmpty()) {
                    String undo = buildUndoDeleteSql(qualified, a, safePkCols, dialect);
                    deleteUndo++;
                    diffs.add(buildDiffItem(diffs.size() + 1, "INSERT", dbName, tableName, b, a, new ArrayList<>(a.keySet()), undo));
                    script.append(undo).append("\n");
                } else {
                    List<String> changed = new ArrayList<>();
                    for (String k : b.keySet()) {
                        if (!Objects.equals(b.get(k), a.get(k))) {
                            changed.add(k);
                        }
                    }
                    String undo = buildUndoUpdateSql(qualified, b, a, safePkCols, dialect);
                    updateUndo++;
                    diffs.add(buildDiffItem(diffs.size() + 1, "UPDATE", dbName, tableName, b, a, changed, undo));
                    script.append(undo).append("\n");
                }
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalEvents", diffs.size());
        summary.put("insertUndoCount", insertUndo);
        summary.put("updateUndoCount", updateUndo);
        summary.put("deleteUndoCount", deleteUndo);
        summary.put("affectedTables", List.of(dbName != null && !dbName.isEmpty() ? (dbName + "." + tableName) : tableName));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("dialect", dialect.name().toLowerCase(Locale.ROOT));
        res.put("diffs", diffs);
        res.put("undoScript", script.toString());
        res.put("summary", summary);
        res.put("probeStatus", "PARSED");
        return res;
    }

    private Map<String, Object> previewAsOfTimestampFlashback(DbInstance instance,
                                                              String dbName,
                                                              String tableName,
                                                              String dialectName,
                                                              FlashbackPreviewRequest req) {
        if (tableName == null || tableName.isBlank()) {
            throw new BusinessException("A0400", "AS OF TIMESTAMP 闪回模式必须指定目标表名");
        }
        String ts = req.getTargetTimestamp() != null ? req.getTargetTimestamp().trim() : "";
        if (!SAFE_TIMESTAMP.matcher(ts).matches()) {
            throw new BusinessException("A0400", "闪回时间点格式非法，请使用 yyyy-MM-dd HH:mm:ss 格式");
        }
        String normalizedTs = ts.replace('T', ' ');
        int limit = req.getMaxRows() != null ? Math.max(1, Math.min(req.getMaxRows(), 1000)) : 200;
        SqlDialect dialect = toSqlDialect(dialectName);
        String qualified = qualifyTable(dbName, tableName, dialect);
        List<String> pkCols = (req.getPrimaryKeyColumns() != null && !req.getPrimaryKeyColumns().isEmpty())
                ? req.getPrimaryKeyColumns().stream().map(c -> validateIdentifier(c, "主键列")).toList()
                : List.of("id");

        String safeWhere = "";
        if (req.getWhereClause() != null && !req.getWhereClause().isBlank()) {
            safeWhere = " WHERE " + DataArchivingService.validateFilterCondition(req.getWhereClause(), dialectName);
        }

        String snapshotSql;
        String currentSql;
        if ("oracle".equalsIgnoreCase(dialectName) || "dameng".equalsIgnoreCase(dialectName)) {
            snapshotSql = "SELECT * FROM " + qualified + " AS OF TIMESTAMP TO_TIMESTAMP('" + normalizedTs
                    + "', 'YYYY-MM-DD HH24:MI:SS')" + safeWhere + " FETCH FIRST " + limit + " ROWS ONLY";
            currentSql = "SELECT * FROM " + qualified + safeWhere + " FETCH FIRST " + limit + " ROWS ONLY";
        } else {
            snapshotSql = "SELECT * FROM " + qualified + " AS OF TIMESTAMP '" + normalizedTs + "'" + safeWhere + " LIMIT " + limit;
            currentSql = "SELECT * FROM " + qualified + safeWhere + " LIMIT " + limit;
        }

        if (instance != null && targetDataSourceManager != null) {
            String password = dbInstanceService.resolvePassword(instance);
            String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dialectName, instance.getJdbcUrl(), dbName);
            try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
                List<Map<String, Object>> pastRows = queryRowsForFlashback(conn, snapshotSql, limit);
                List<Map<String, Object>> nowRows = queryRowsForFlashback(conn, currentSql, limit);
                Map<String, Object> diffResult = diffSnapshotRowsByPk(dbName, tableName, pastRows, nowRows, pkCols, dialect);
                diffResult.put("mode", "AS_OF_TIMESTAMP");
                diffResult.put("instanceId", instance.getId());
                diffResult.put("targetTimestamp", normalizedTs);
                diffResult.put("snapshotSql", snapshotSql);
                diffResult.put("probeStatus", "LIVE_PROBED");
                return diffResult;
            } catch (Exception ex) {
                log.warn("实时执行 AS OF TIMESTAMP 闪回对比降级返回模板: {}", ex.getMessage());
            }
        }

        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("mode", "AS_OF_TIMESTAMP");
        fallback.put("instanceId", instance != null ? instance.getId() : null);
        fallback.put("dialect", dialectName);
        fallback.put("targetTimestamp", normalizedTs);
        fallback.put("snapshotSql", snapshotSql);
        fallback.put("currentSql", currentSql);
        fallback.put("diffs", Collections.emptyList());
        fallback.put("undoScript", "-- 快照对比查询（请在支持 MVCC 历史快照的实例上确认 GC 保留窗口后执行）：\n" + snapshotSql + ";\n");
        fallback.put("summary", Map.of("totalEvents", 0, "insertUndoCount", 0, "updateUndoCount", 0, "deleteUndoCount", 0));
        fallback.put("probeStatus", "TEMPLATE_ONLY");
        fallback.put("message", "当前目标实例不可达或历史快照超出 GC 窗口，已生成安全的只读时间点对比语句模板");
        return fallback;
    }

    public static Map<String, Object> diffSnapshotRowsByPk(String dbName,
                                                           String tableName,
                                                           List<Map<String, Object>> historicalRows,
                                                           List<Map<String, Object>> currentRows,
                                                           List<String> pkCols,
                                                           SqlDialect dialect) {
        String qualified = qualifyTable(dbName, tableName, dialect);
        Map<String, Map<String, Object>> pastMap = new LinkedHashMap<>();
        for (Map<String, Object> r : historicalRows) {
            pastMap.put(buildPkKey(r, pkCols), r);
        }
        Map<String, Map<String, Object>> nowMap = new LinkedHashMap<>();
        for (Map<String, Object> r : currentRows) {
            nowMap.put(buildPkKey(r, pkCols), r);
        }

        List<Map<String, Object>> diffs = new ArrayList<>();
        StringBuilder script = new StringBuilder("-- Pacer AS OF TIMESTAMP 时间点快照逆向回滚脚本\n");
        int ins = 0, upd = 0, del = 0;

        for (Map.Entry<String, Map<String, Object>> e : pastMap.entrySet()) {
            Map<String, Object> pastRow = e.getValue();
            Map<String, Object> nowRow = nowMap.get(e.getKey());
            if (nowRow == null) {
                String undo = buildUndoInsertSql(qualified, pastRow, dialect);
                ins++;
                diffs.add(buildDiffItem(diffs.size() + 1, "DELETE", dbName, tableName, pastRow, Collections.emptyMap(), new ArrayList<>(pastRow.keySet()), undo));
                script.append(undo).append("\n");
            } else {
                List<String> changed = new ArrayList<>();
                for (String col : pastRow.keySet()) {
                    if (!Objects.equals(String.valueOf(pastRow.get(col)), String.valueOf(nowRow.get(col)))) {
                        changed.add(col);
                    }
                }
                if (!changed.isEmpty()) {
                    String undo = buildUndoUpdateSql(qualified, pastRow, nowRow, pkCols, dialect);
                    upd++;
                    diffs.add(buildDiffItem(diffs.size() + 1, "UPDATE", dbName, tableName, pastRow, nowRow, changed, undo));
                    script.append(undo).append("\n");
                }
            }
        }
        for (Map.Entry<String, Map<String, Object>> e : nowMap.entrySet()) {
            if (!pastMap.containsKey(e.getKey())) {
                String undo = buildUndoDeleteSql(qualified, e.getValue(), pkCols, dialect);
                del++;
                diffs.add(buildDiffItem(diffs.size() + 1, "INSERT", dbName, tableName, Collections.emptyMap(), e.getValue(), new ArrayList<>(e.getValue().keySet()), undo));
                script.append(undo).append("\n");
            }
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("dialect", dialect.name().toLowerCase(Locale.ROOT));
        res.put("diffs", diffs);
        res.put("undoScript", script.toString());
        res.put("summary", Map.of(
                "totalEvents", diffs.size(),
                "insertUndoCount", ins,
                "updateUndoCount", upd,
                "deleteUndoCount", del
        ));
        return res;
    }

    /**
     * 将生成的闪回补偿 SQL 打包创建标准 DATA_RECOVERY 审批工单（或返回标准预填载荷）
     */
    public Map<String, Object> createFlashbackTicket(SysUser user, FlashbackTicketRequest req) {
        if (req == null || req.getInstanceId() == null) {
            throw new BusinessException("A0400", "目标实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(req.getInstanceId(), user);
        String dbName = validateOptionalIdentifier(req.getDbName(), "数据库名");
        if (dbName.isEmpty() && instance.getDatabaseName() != null) {
            dbName = validateOptionalIdentifier(instance.getDatabaseName(), "数据库名");
        }
        String undoSql = req.getUndoSql() != null ? req.getUndoSql().trim() : "";
        if (undoSql.isEmpty()) {
            throw new BusinessException("A0400", "补偿回滚 SQL 不能为空");
        }
        validateUndoSqlStatementsOnlyDml(undoSql, instance.getDbType());

        String reason = (req.getReason() != null && !req.getReason().isBlank())
                ? req.getReason().trim()
                : "时间点闪回误删改逆向补偿回滚";
        int expectedRows = req.getExpectedRows() != null && req.getExpectedRows() > 0 ? req.getExpectedRows() : 1;

        Map<String, Object> prefill = new LinkedHashMap<>();
        prefill.put("instanceId", instance.getId());
        prefill.put("instanceName", instance.getName());
        prefill.put("dbName", dbName);
        prefill.put("type", "DATA_RECOVERY");
        prefill.put("reason", reason);
        prefill.put("sqlText", undoSql);
        prefill.put("expectedRows", expectedRows);

        boolean autoSubmit = !Boolean.FALSE.equals(req.getAutoSubmit());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("prefillPayload", prefill);

        if (autoSubmit && ticketService != null && user != null && user.getUsername() != null) {
            try {
                SqlTicket ticket = ticketService.submitTicket(
                        user.getUsername(), instance.getId(), dbName,
                        "DATA_RECOVERY", reason, undoSql, null, expectedRows, null, null);
                out.put("created", true);
                out.put("ticketId", ticket != null && ticket.getId() != null ? String.valueOf(ticket.getId()) : null);
                out.put("businessKey", ticket != null ? ticket.getBusinessKey() : null);
                out.put("status", ticket != null ? ticket.getStatus() : "AUDITING");
                out.put("message", "已成功创建数据恢复审批工单，请等待审批通过后执行");
                return out;
            } catch (Exception ex) {
                log.warn("闪回回滚自动建单降级为预填载荷返回: {}", ex.getMessage());
                out.put("created", false);
                out.put("fallbackReason", ex.getMessage());
                out.put("message", "已生成标准回滚工单预填数据，请在工单创建页核对并提交");
                return out;
            }
        }

        out.put("created", false);
        out.put("message", "已生成标准回滚工单预填载荷，可直接带入工单发起页提交审批");
        return out;
    }

    private static void validateUndoSqlStatementsOnlyDml(String undoSql, String dbType) {
        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> stmts;
        try {
            stmts = SQLUtils.parseStatements(undoSql, druidType);
        } catch (Exception e) {
            throw new BusinessException("A0400", "补偿 SQL 语法解析失败，请核查后再创建回滚工单");
        }
        if (stmts == null || stmts.isEmpty()) {
            throw new BusinessException("A0400", "未检测到有效的回滚 SQL 语句");
        }
        for (SQLStatement stmt : stmts) {
            if (!(stmt instanceof SQLInsertStatement
                    || stmt instanceof SQLUpdateStatement
                    || stmt instanceof SQLDeleteStatement)) {
                throw new BusinessException("A0403", "安全拦截：闪回回滚工单仅允许包含 INSERT / UPDATE / DELETE 补偿语句");
            }
        }
    }

    private static final class RawBinlogEvent {
        final String op;
        final String db;
        final String table;
        final LinkedHashMap<String, Object> beforeCols = new LinkedHashMap<>();
        final LinkedHashMap<String, Object> afterCols = new LinkedHashMap<>();

        RawBinlogEvent(String op, String db, String table) {
            this.op = op;
            this.db = db;
            this.table = table;
        }
    }

    private record ParsedBinlogValue(String colName, Object value) {
    }

    private static ParsedBinlogValue parseBinlogColumnValue(String rawExpr, int oneBasedIdx, List<String> overrideCols) {
        String expr = rawExpr;
        String hintCol = null;
        // 提取尾部注释（如 /* INT meta=0 ... */ 或 /* col=mobile */）
        int commentIdx = findOutsideQuotesComment(expr);
        if (commentIdx >= 0) {
            String comment = expr.substring(commentIdx);
            Matcher hintM = Pattern.compile("col=([A-Za-z0-9_$]{1,64})").matcher(comment);
            if (hintM.find()) {
                hintCol = hintM.group(1);
            }
            expr = expr.substring(0, commentIdx).trim();
        }
        String colName;
        if (overrideCols != null && oneBasedIdx >= 1 && oneBasedIdx <= overrideCols.size()) {
            colName = overrideCols.get(oneBasedIdx - 1);
        } else if (hintCol != null && SAFE_IDENTIFIER.matcher(hintCol).matches()) {
            colName = hintCol;
        } else {
            colName = "col_" + oneBasedIdx;
        }

        Object value;
        if ("NULL".equalsIgnoreCase(expr)) {
            value = null;
        } else if (expr.length() >= 2 && expr.startsWith("'") && expr.endsWith("'")) {
            String inner = expr.substring(1, expr.length() - 1);
            value = unescapeBinlogString(inner);
        } else if (expr.matches("^-?\\d+$")) {
            try {
                value = Long.parseLong(expr);
            } catch (NumberFormatException e) {
                value = new BigDecimal(expr);
            }
        } else if (expr.matches("^-?\\d+\\.\\d+$")) {
            value = new BigDecimal(expr);
        } else {
            value = expr;
        }
        return new ParsedBinlogValue(colName, value);
    }

    private static int findOutsideQuotesComment(String s) {
        boolean inQuote = false;
        for (int i = 0; i < s.length() - 1; i++) {
            char c = s.charAt(i);
            if (c == '\\' && inQuote) {
                i++;
                continue;
            }
            if (c == '\'') {
                if (inQuote && i + 1 < s.length() && s.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                inQuote = !inQuote;
            } else if (!inQuote && c == '/' && s.charAt(i + 1) == '*') {
                return i;
            }
        }
        return -1;
    }

    private static String unescapeBinlogString(String inner) {
        StringBuilder sb = new StringBuilder(inner.length());
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '\\' && i + 1 < inner.length()) {
                char next = inner.charAt(++i);
                switch (next) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '\\' -> sb.append('\\');
                    case '\'' -> sb.append('\'');
                    case '"' -> sb.append('"');
                    default -> sb.append(next);
                }
            } else if (c == '\'' && i + 1 < inner.length() && inner.charAt(i + 1) == '\'') {
                sb.append('\'');
                i++;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String buildUndoInsertSql(String qualifiedTable, Map<String, Object> beforeCols, SqlDialect dialect) {
        List<String> cols = new ArrayList<>();
        List<String> vals = new ArrayList<>();
        for (Map.Entry<String, Object> e : beforeCols.entrySet()) {
            cols.add(quoteIdent(e.getKey(), dialect));
            vals.add(SqlLiteral.of(e.getValue(), dialect));
        }
        return "INSERT INTO " + qualifiedTable + " (" + String.join(", ", cols) + ") VALUES (" + String.join(", ", vals) + ");";
    }

    private static String buildUndoUpdateSql(String qualifiedTable,
                                             Map<String, Object> beforeCols,
                                             Map<String, Object> afterCols,
                                             List<String> pkCols,
                                             SqlDialect dialect) {
        List<String> sets = new ArrayList<>();
        for (Map.Entry<String, Object> e : beforeCols.entrySet()) {
            if (!Objects.equals(e.getValue(), afterCols.get(e.getKey()))) {
                sets.add(quoteIdent(e.getKey(), dialect) + " = " + SqlLiteral.of(e.getValue(), dialect));
            }
        }
        if (sets.isEmpty()) {
            for (Map.Entry<String, Object> e : beforeCols.entrySet()) {
                sets.add(quoteIdent(e.getKey(), dialect) + " = " + SqlLiteral.of(e.getValue(), dialect));
            }
        }
        String where = buildWhereClause(afterCols.isEmpty() ? beforeCols : afterCols, pkCols, dialect);
        String limitSuffix = dialect == SqlDialect.MYSQL ? " LIMIT 1" : "";
        return "UPDATE " + qualifiedTable + " SET " + String.join(", ", sets) + " WHERE " + where + limitSuffix + ";";
    }

    private static String buildUndoDeleteSql(String qualifiedTable,
                                             Map<String, Object> afterCols,
                                             List<String> pkCols,
                                             SqlDialect dialect) {
        String where = buildWhereClause(afterCols, pkCols, dialect);
        String limitSuffix = dialect == SqlDialect.MYSQL ? " LIMIT 1" : "";
        return "DELETE FROM " + qualifiedTable + " WHERE " + where + limitSuffix + ";";
    }

    private static String buildWhereClause(Map<String, Object> row, List<String> pkCols, SqlDialect dialect) {
        List<String> conds = new ArrayList<>();
        if (pkCols != null && !pkCols.isEmpty()) {
            boolean allPkPresent = true;
            for (String pk : pkCols) {
                if (!row.containsKey(pk)) {
                    allPkPresent = false;
                    break;
                }
            }
            if (allPkPresent) {
                for (String pk : pkCols) {
                    conds.add(buildEqPredicate(pk, row.get(pk), dialect));
                }
                return String.join(" AND ", conds);
            }
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            conds.add(buildEqPredicate(e.getKey(), e.getValue(), dialect));
        }
        return String.join(" AND ", conds);
    }

    private static String buildEqPredicate(String col, Object val, SqlDialect dialect) {
        String qCol = quoteIdent(col, dialect);
        if (val == null) {
            return qCol + " IS NULL";
        }
        return qCol + " = " + SqlLiteral.of(val, dialect);
    }

    private static LinkedHashMap<String, Object> sanitizeRowKeys(Map<String, Object> row) {
        LinkedHashMap<String, Object> clean = new LinkedHashMap<>();
        if (row != null) {
            for (Map.Entry<String, Object> e : row.entrySet()) {
                String safeCol = validateIdentifier(e.getKey(), "列名");
                clean.put(safeCol, e.getValue());
            }
        }
        return clean;
    }

    private static Map<String, Object> buildDiffItem(int idx, String op, String db, String tbl,
                                                     Map<String, Object> before, Map<String, Object> after,
                                                     List<String> changed, String undoSql) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eventIndex", idx);
        m.put("operationType", op);
        m.put("dbName", db != null ? db : "");
        m.put("tableName", tbl);
        m.put("beforeRow", before);
        m.put("afterRow", after);
        m.put("changedColumns", changed);
        m.put("undoSql", undoSql);
        return m;
    }

    private static String buildPkKey(Map<String, Object> row, List<String> pkCols) {
        StringBuilder sb = new StringBuilder();
        for (String pk : pkCols) {
            sb.append(row.get(pk)).append('\u001F');
        }
        return sb.toString();
    }

    private List<String> tryFetchTableColumnNames(DbInstance instance, String dbName, String tableName) {
        List<String> cols = new ArrayList<>();
        try {
            String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
            String password = dbInstanceService.resolvePassword(instance);
            String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), dbName);
            try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, 8);
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION")) {
                ps.setQueryTimeout(8);
                ps.setString(1, dbName);
                ps.setString(2, tableName);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String c = rs.getString(1);
                        if (c != null && SAFE_IDENTIFIER.matcher(c).matches()) {
                            cols.add(c);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return cols;
    }

    private List<Map<String, Object>> queryRowsForFlashback(Connection conn, String sql, int limit) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            stmt.setMaxRows(limit);
            try (ResultSet rs = stmt.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int colCount = md.getColumnCount();
                while (rs.next()) {
                    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= colCount; i++) {
                        String col = md.getColumnLabel(i);
                        if (col == null || col.isBlank()) col = md.getColumnName(i);
                        row.put(col, rs.getObject(i));
                    }
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    // =========================================================================
    // Flagship #2 — 全库敏感字段自动扫描发现与一键配置动态脱敏
    // =========================================================================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SensitiveScanRequest {
        private Long instanceId;
        private String dbName;
        private List<String> tableNames;
        private Boolean sampleData;
        private Integer maxTables;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ApplyMaskingRulesRequest {
        private List<Long> findingIds;
        private String scanBatchId;
        private Map<Long, String> algorithmOverrides;
    }

    public record SensitiveClassification(String category, String level, int confidenceScore,
                                          String recommendedAlgorithm, String matchReason) {
    }

    /**
     * 严格 Luhn (Mod-10) 银行卡号校验算法
     */
    public static boolean isValidLuhn(String raw) {
        if (raw == null) return false;
        String digits = raw.replaceAll("[\\s-]", "");
        if (!SAFE_BANK_CARD_SAMPLE.matcher(digits).matches()) {
            return false;
        }
        // 拒绝全相同数字（如 0000000000000000）
        if (digits.chars().distinct().count() <= 1) {
            return false;
        }
        int sum = 0;
        boolean alt = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int n = digits.charAt(i) - '0';
            if (alt) {
                n *= 2;
                if (n > 9) n -= 9;
            }
            sum += n;
            alt = !alt;
        }
        return sum % 10 == 0;
    }

    /**
     * 中国大陆 18 位居民身份证号校验（含 GB 11643-1999 校验位）
     */
    public static boolean isValidChinaIdCard(String raw) {
        if (raw == null) return false;
        String s = raw.trim().toUpperCase(Locale.ROOT);
        if (!SAFE_ID_CARD_SAMPLE.matcher(s).matches()) {
            return false;
        }
        int[] weights = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
        char[] checkCodes = {'1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'};
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            sum += (s.charAt(i) - '0') * weights[i];
        }
        return s.charAt(17) == checkCodes[sum % 11];
    }

    /**
     * 纯函数综合字段名/注释语义 + 样本值正则/Luhn/身份证校验识别敏感分类与 L1~L4 等级
     */
    public static SensitiveClassification classifySensitiveColumn(String columnName,
                                                                  String dataType,
                                                                  String columnComment,
                                                                  List<String> samples) {
        String col = columnName != null ? columnName.trim().toLowerCase(Locale.ROOT) : "";
        String cmt = columnComment != null ? columnComment.trim().toLowerCase(Locale.ROOT) : "";
        String semantic = col + " " + cmt;

        String semCat = matchSemanticCategory(col, semantic);

        List<String> cleanSamples = new ArrayList<>();
        if (samples != null) {
            for (String s : samples) {
                if (s != null && !s.isBlank() && !"NULL".equalsIgnoreCase(s.trim())) {
                    cleanSamples.add(s.trim());
                }
            }
        }

        int n = cleanSamples.size();
        int phoneHits = 0, idCardHits = 0, bankHits = 0, emailHits = 0, addrHits = 0, nameHits = 0, tokenHits = 0;
        for (String v : cleanSamples) {
            if (isValidChinaIdCard(v)) idCardHits++;
            else if (SAFE_PHONE_SAMPLE.matcher(v).matches()) phoneHits++;
            else if (isValidLuhn(v)) bankHits++;
            else if (SAFE_EMAIL_SAMPLE.matcher(v).matches()) emailHits++;
            else if (SAFE_TOKEN_SAMPLE.matcher(v).matches()) tokenHits++;
            else if (SAFE_ADDRESS_SAMPLE.matcher(v).matches()) addrHits++;
            else if (SAFE_CN_NAME_SAMPLE.matcher(v).matches()) nameHits++;
        }

        String sampleCat = null;
        double sampleRatio = 0.0;
        if (n > 0) {
            if (idCardHits * 1.0 / n >= 0.4) { sampleCat = "ID_CARD"; sampleRatio = idCardHits * 1.0 / n; }
            else if (bankHits * 1.0 / n >= 0.4) { sampleCat = "BANK_CARD"; sampleRatio = bankHits * 1.0 / n; }
            else if (phoneHits * 1.0 / n >= 0.4) { sampleCat = "PHONE"; sampleRatio = phoneHits * 1.0 / n; }
            else if (emailHits * 1.0 / n >= 0.4) { sampleCat = "EMAIL"; sampleRatio = emailHits * 1.0 / n; }
            else if (tokenHits * 1.0 / n >= 0.5 && "SECRET_TOKEN".equals(semCat)) { sampleCat = "SECRET_TOKEN"; sampleRatio = tokenHits * 1.0 / n; }
            else if (addrHits * 1.0 / n >= 0.4) { sampleCat = "ADDRESS"; sampleRatio = addrHits * 1.0 / n; }
            else if (nameHits * 1.0 / n >= 0.5 && "NAME".equals(semCat)) { sampleCat = "NAME"; sampleRatio = nameHits * 1.0 / n; }
        }

        String finalCat;
        int confidence;
        String reason;
        if (sampleCat != null && sampleCat.equals(semCat)) {
            finalCat = sampleCat;
            confidence = Math.min(99, 90 + (int) Math.round(sampleRatio * 9));
            reason = "列名注释语义与样本内容双重命中";
        } else if (sampleCat != null) {
            finalCat = sampleCat;
            confidence = Math.min(95, 82 + (int) Math.round(sampleRatio * 12));
            reason = "低负载样本正则与算法校验命中 (" + Math.round(sampleRatio * 100) + "%)";
        } else if (semCat != null) {
            finalCat = semCat;
            confidence = n > 0 ? 74 : 78;
            reason = "列名/字段注释语义命中";
        } else {
            return null;
        }

        return switch (finalCat) {
            case "ID_CARD" -> new SensitiveClassification("ID_CARD", "L4", confidence, "ID_CARD", reason);
            case "BANK_CARD" -> new SensitiveClassification("BANK_CARD", "L4", confidence, "BANK_CARD", reason);
            case "SECRET_TOKEN" -> new SensitiveClassification("SECRET_TOKEN", "L4", confidence, "PASSWORD", reason);
            case "PHONE" -> new SensitiveClassification("PHONE", "L3", confidence, "PHONE", reason);
            case "ADDRESS" -> new SensitiveClassification("ADDRESS", "L3", confidence, "ADDRESS", reason);
            case "EMAIL" -> new SensitiveClassification("EMAIL", "L2", confidence, "EMAIL", reason);
            case "NAME" -> new SensitiveClassification("NAME", "L2", confidence, "NAME", reason);
            default -> new SensitiveClassification(finalCat, "L1", confidence, "PASSWORD", reason);
        };
    }

    private static String matchSemanticCategory(String col, String semantic) {
        if (col.equals("id") || col.endsWith("_id") && !col.contains("card") && !col.contains("cert") && !col.contains("identity")) {
            return null;
        }
        if (containsAny(semantic, "id_card", "idcard", "identity_no", "citizen_id", "cert_no", "id_number", "身份证")) {
            return "ID_CARD";
        }
        if (containsAny(semantic, "bank_card", "bankcard", "card_no", "bank_acct", "bank_account", "pan_no", "银行卡", "借记卡", "信用卡号")) {
            return "BANK_CARD";
        }
        if (containsAny(semantic, "password", "passwd", "pwd", "secret", "api_key", "apikey", "access_key", "private_key", "auth_token", "refresh_token", "access_token", "密码", "密钥", "秘钥", "令牌")) {
            return "SECRET_TOKEN";
        }
        if (containsAny(semantic, "mobile", "phone", "tel_no", "telephone", "cellphone", "contact_phone", "手机", "联系电话", "电话号")) {
            return "PHONE";
        }
        if (containsAny(semantic, "email", "e_mail", "mail_addr", "邮箱", "电子邮件")) {
            return "EMAIL";
        }
        if (containsAny(semantic, "address", "home_addr", "detail_addr", "shipping_addr", "住址", "家庭地址", "收货地址", "联系地址")) {
            return "ADDRESS";
        }
        if (containsAny(semantic, "real_name", "realname", "full_name", "fullname", "true_name", "cust_name", "customer_name", "contact_name", "holder_name", "姓名", "真实姓名")) {
            return "NAME";
        }
        return null;
    }

    /**
     * 扫描目标实例库表，识别敏感字段并写入 sensitive_scan_finding
     */
    public Map<String, Object> scanSensitiveColumns(SysUser user, SensitiveScanRequest req) {
        if (req == null || req.getInstanceId() == null) {
            throw new BusinessException("A0400", "目标实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(req.getInstanceId(), user);
        String tenantId = resolveTenantId(user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String dbName = validateOptionalIdentifier(req.getDbName(), "数据库名");
        if (dbName.isEmpty()) {
            dbName = validateOptionalIdentifier(instance.getDatabaseName(), "数据库名");
        }
        if (dbName.isEmpty()) {
            throw new BusinessException("A0400", "请指定待扫描的目标数据库名称");
        }

        Set<String> filterTables = new LinkedHashSet<>();
        if (req.getTableNames() != null) {
            for (String t : req.getTableNames()) {
                if (t != null && !t.isBlank()) {
                    filterTables.add(validateIdentifier(t, "表名").toLowerCase(Locale.ROOT));
                }
            }
        }
        boolean sampleEnabled = !Boolean.FALSE.equals(req.getSampleData());
        int maxTables = req.getMaxTables() != null
                ? Math.max(1, Math.min(req.getMaxTables(), 200))
                : SENSITIVE_MAX_TABLES;

        String scanBatchId = "SCAN-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        Set<String> existingRuleKeys = loadExistingMaskingRuleKeys(tenantId, instance.getId(), dbName);

        List<SensitiveScanFinding> findings = new ArrayList<>();
        int scannedTables = 0;
        int scannedColumns = 0;
        String probeStatus = "COMPLETED";

        String password = dbInstanceService.resolvePassword(instance);
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), dbName);
        SqlDialect dialect = toSqlDialect(dbType);

        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            Map<String, List<ColumnMeta>> tableCols = fetchSchemaColumns(conn, dbType, dbName, filterTables, maxTables);
            scannedTables = tableCols.size();
            Date now = new Date();

            for (Map.Entry<String, List<ColumnMeta>> te : tableCols.entrySet()) {
                String tbl = te.getKey();
                List<ColumnMeta> cols = te.getValue();
                scannedColumns += cols.size();

                Map<String, List<String>> sampleMap = sampleEnabled
                        ? fetchLowLoadSamples(conn, dbName, tbl, cols, dialect)
                        : Collections.emptyMap();

                for (ColumnMeta cm : cols) {
                    List<String> colSamples = sampleMap.getOrDefault(cm.columnName.toLowerCase(Locale.ROOT), Collections.emptyList());
                    SensitiveClassification cls = classifySensitiveColumn(cm.columnName, cm.dataType, cm.comment, colSamples);
                    if (cls == null) continue;

                    String ruleKey = (tbl + "." + cm.columnName).toLowerCase(Locale.ROOT);
                    SensitiveScanFinding entity = SensitiveScanFinding.builder()
                            .tenantId(tenantId)
                            .scanBatchId(scanBatchId)
                            .instanceId(instance.getId())
                            .dbName(dbName)
                            .tableName(tbl)
                            .columnName(cm.columnName)
                            .dataType(truncate(cm.dataType, 64))
                            .columnComment(truncate(cm.comment, 255))
                            .sensitiveCategory(cls.category())
                            .sensitivityLevel(cls.level())
                            .confidenceScore(cls.confidenceScore())
                            .recommendedAlgorithm(cls.recommendedAlgorithm())
                            .ruleApplied(existingRuleKeys.contains(ruleKey) ? 1 : 0)
                            .createdAt(now)
                            .instanceName(instance.getName())
                            .build();
                    sensitiveFindingMapper.insert(entity);
                    findings.add(entity);
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            log.warn("敏感字段扫描目标库 {} ({}) 异常: {}", instance.getName(), dbName, ex.getMessage());
            throw new BusinessException("A0500", "扫描目标库「" + instance.getName() + "." + dbName + "」失败，请检查连通性与只读元数据权限：" + SqlQueryService.sanitizeDbError(ex));
        }

        Map<String, Integer> levelBreakdown = new LinkedHashMap<>();
        levelBreakdown.put("L4", 0);
        levelBreakdown.put("L3", 0);
        levelBreakdown.put("L2", 0);
        levelBreakdown.put("L1", 0);
        for (SensitiveScanFinding f : findings) {
            levelBreakdown.merge(f.getSensitivityLevel(), 1, Integer::sum);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scanBatchId", scanBatchId);
        result.put("instanceId", instance.getId());
        result.put("instanceName", instance.getName());
        result.put("dbName", dbName);
        result.put("scannedTables", scannedTables);
        result.put("scannedColumns", scannedColumns);
        result.put("findingCount", findings.size());
        result.put("levelBreakdown", levelBreakdown);
        result.put("findings", findings);
        result.put("probeStatus", probeStatus);
        return result;
    }

    public List<SensitiveScanFinding> listSensitiveFindings(SysUser user,
                                                            Long instanceId,
                                                            String dbName,
                                                            String scanBatchId,
                                                            String sensitivityLevel,
                                                            String category,
                                                            Boolean onlyUnapplied,
                                                            int limit) {
        String tenantId = resolveTenantId(user);
        int safeLimit = Math.max(1, Math.min(limit > 0 ? limit : 200, 500));
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
        }
        QueryWrapper<SensitiveScanFinding> qw = new QueryWrapper<SensitiveScanFinding>()
                .eq("tenant_id", tenantId)
                .orderByDesc("id")
                .last("LIMIT " + safeLimit);
        if (instanceId != null) qw.eq("instance_id", instanceId);
        if (dbName != null && !dbName.isBlank()) qw.eq("db_name", validateIdentifier(dbName, "库名"));
        if (scanBatchId != null && !scanBatchId.isBlank()) qw.eq("scan_batch_id", scanBatchId.trim());
        if (sensitivityLevel != null && !sensitivityLevel.isBlank()) qw.eq("sensitivity_level", sensitivityLevel.trim().toUpperCase(Locale.ROOT));
        if (category != null && !category.isBlank()) qw.eq("sensitive_category", category.trim().toUpperCase(Locale.ROOT));
        if (Boolean.TRUE.equals(onlyUnapplied)) qw.eq("rule_applied", 0);

        List<SensitiveScanFinding> rows = sensitiveFindingMapper.selectList(qw);
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }
        Map<Long, String> instNames = buildVisibleInstanceNameMap(user);
        List<SensitiveScanFinding> visible = new ArrayList<>();
        for (SensitiveScanFinding f : rows) {
            if (f == null) continue;
            if (instanceId == null && f.getInstanceId() != null && !instNames.containsKey(f.getInstanceId())) {
                continue;
            }
            f.setInstanceName(instNames.getOrDefault(f.getInstanceId(), "#" + f.getInstanceId()));
            visible.add(f);
        }
        return visible;
    }

    /**
     * 批量一键写入/更新 DataMaskingRule 并标记 sensitive_scan_finding.rule_applied = 1
     */
    public Map<String, Object> applyMaskingRulesFromFindings(SysUser user, ApplyMaskingRulesRequest req) {
        if (req == null) {
            throw new BusinessException("A0400", "请求参数不能为空");
        }
        String tenantId = resolveTenantId(user);
        List<SensitiveScanFinding> targets;
        if (req.getFindingIds() != null && !req.getFindingIds().isEmpty()) {
            targets = sensitiveFindingMapper.selectList(new QueryWrapper<SensitiveScanFinding>()
                    .eq("tenant_id", tenantId)
                    .in("id", req.getFindingIds()));
        } else if (req.getScanBatchId() != null && !req.getScanBatchId().isBlank()) {
            targets = sensitiveFindingMapper.selectList(new QueryWrapper<SensitiveScanFinding>()
                    .eq("tenant_id", tenantId)
                    .eq("scan_batch_id", req.getScanBatchId().trim()));
        } else {
            throw new BusinessException("A0400", "请至少选择一条待配置的敏感字段发现记录或指定扫描批次号");
        }

        if (targets == null || targets.isEmpty()) {
            throw new BusinessException("A0404", "未找到属于当前租户的敏感字段扫描记录");
        }

        Map<Long, String> overrides = req.getAlgorithmOverrides() != null ? req.getAlgorithmOverrides() : Collections.emptyMap();
        int createdCount = 0;
        int updatedCount = 0;
        List<Long> appliedIds = new ArrayList<>();
        Date now = new Date();

        for (SensitiveScanFinding f : targets) {
            dbInstanceService.requireInstanceAccess(f.getInstanceId(), user);
            String algo = overrides.getOrDefault(f.getId(), f.getRecommendedAlgorithm());
            if (algo == null || algo.isBlank()) {
                algo = "PASSWORD";
            }
            algo = algo.trim().toUpperCase(Locale.ROOT);

            DataMaskingRule existing = dataMaskingRuleMapper.selectOne(new QueryWrapper<DataMaskingRule>()
                    .eq("tenant_id", tenantId)
                    .eq("instance_id", f.getInstanceId())
                    .eq("db_name", f.getDbName())
                    .eq("table_name", f.getTableName())
                    .eq("column_name", f.getColumnName())
                    .last("LIMIT 1"));

            if (existing != null) {
                existing.setRuleType(algo);
                existing.setColumnType(f.getDataType());
                existing.setColumnComment(f.getColumnComment());
                existing.setStatus(1);
                existing.setDescription("自动敏感发现一键配置 [" + f.getSensitivityLevel() + "/" + f.getSensitiveCategory() + "]");
                existing.setUpdateTime(now);
                dataMaskingRuleMapper.updateById(existing);
                updatedCount++;
            } else {
                DataMaskingRule created = DataMaskingRule.builder()
                        .tenantId(tenantId)
                        .instanceId(f.getInstanceId())
                        .dbName(f.getDbName())
                        .tableName(f.getTableName())
                        .columnName(f.getColumnName())
                        .columnType(f.getDataType())
                        .columnComment(f.getColumnComment())
                        .ruleType(algo)
                        .status(1)
                        .description("自动敏感发现一键配置 [" + f.getSensitivityLevel() + "/" + f.getSensitiveCategory() + "]")
                        .createTime(now)
                        .updateTime(now)
                        .build();
                dataMaskingRuleMapper.insert(created);
                createdCount++;
            }

            f.setRuleApplied(1);
            sensitiveFindingMapper.updateById(f);
            appliedIds.add(f.getId());
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("appliedCount", appliedIds.size());
        res.put("createdCount", createdCount);
        res.put("updatedCount", updatedCount);
        res.put("findingIds", appliedIds);
        return res;
    }

    private record ColumnMeta(String columnName, String dataType, String comment) {
    }

    private Map<String, List<ColumnMeta>> fetchSchemaColumns(Connection conn, String dbType, String dbName,
                                                             Set<String> filterTables, int maxTables) throws Exception {
        Map<String, List<ColumnMeta>> byTable = new LinkedHashMap<>();
        String sql;
        if ("postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
            sql = "SELECT table_name, column_name, data_type, '' AS column_comment " +
                    "FROM information_schema.columns WHERE table_schema IN (?, 'public') ORDER BY table_name, ordinal_position";
        } else {
            sql = "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, COLUMN_COMMENT " +
                    "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME, ORDINAL_POSITION";
        }
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            ps.setString(1, dbName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tbl = rs.getString(1);
                    String col = rs.getString(2);
                    if (tbl == null || col == null || !SAFE_IDENTIFIER.matcher(tbl).matches() || !SAFE_IDENTIFIER.matcher(col).matches()) {
                        continue;
                    }
                    if (!filterTables.isEmpty() && !filterTables.contains(tbl.toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    if (!byTable.containsKey(tbl) && byTable.size() >= maxTables) {
                        continue;
                    }
                    byTable.computeIfAbsent(tbl, k -> new ArrayList<>())
                            .add(new ColumnMeta(col, safeString(rs.getString(3)), safeString(rs.getString(4))));
                }
            }
        }
        return byTable;
    }

    private Map<String, List<String>> fetchLowLoadSamples(Connection conn, String dbName, String tableName,
                                                          List<ColumnMeta> cols, SqlDialect dialect) {
        Map<String, List<String>> samples = new HashMap<>();
        List<String> selectedCols = new ArrayList<>();
        for (ColumnMeta c : cols) {
            if (isTextOrNumericType(c.dataType)) {
                selectedCols.add(quoteIdent(c.columnName, dialect));
            }
            if (selectedCols.size() >= 30) break;
        }
        if (selectedCols.isEmpty()) {
            return samples;
        }
        String qualified = qualifyTable(dbName, tableName, dialect);
        String sql = "SELECT " + String.join(", ", selectedCols) + " FROM " + qualified + " LIMIT " + SENSITIVE_SAMPLE_ROWS;
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(5);
            stmt.setMaxRows(SENSITIVE_SAMPLE_ROWS);
            try (ResultSet rs = stmt.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int cc = md.getColumnCount();
                while (rs.next()) {
                    for (int i = 1; i <= cc; i++) {
                        String label = md.getColumnLabel(i);
                        Object val = rs.getObject(i);
                        if (label != null && val != null) {
                            String str = String.valueOf(val).trim();
                            if (!str.isEmpty() && str.length() <= 128) {
                                samples.computeIfAbsent(label.toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(str);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("低负载采样表 {}.{} 跳过: {}", dbName, tableName, e.getMessage());
        }
        return samples;
    }

    private Set<String> loadExistingMaskingRuleKeys(String tenantId, Long instanceId, String dbName) {
        Set<String> keys = new HashSet<>();
        try {
            List<DataMaskingRule> rules = dataMaskingRuleMapper.selectList(new QueryWrapper<DataMaskingRule>()
                    .eq("tenant_id", tenantId)
                    .eq("instance_id", instanceId)
                    .eq("db_name", dbName)
                    .eq("status", 1));
            if (rules != null) {
                for (DataMaskingRule r : rules) {
                    if (r.getTableName() != null && r.getColumnName() != null) {
                        keys.add((r.getTableName() + "." + r.getColumnName()).toLowerCase(Locale.ROOT));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return keys;
    }

    private static boolean isTextOrNumericType(String dt) {
        if (dt == null || dt.isBlank()) return true;
        String lower = dt.toLowerCase(Locale.ROOT);
        return !lower.contains("blob") && !lower.contains("binary") && !lower.contains("bytea") && !lower.contains("geometry");
    }

    // =========================================================================
    // Flagship #3 — 跨实例异构联邦 SQL 查询（纯 Java 内存关系执行引擎）
    // =========================================================================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FederatedSourceSpec {
        private String alias;
        private Long instanceId;
        private String dbName;
        private String tableOrSql;
        private Integer limit;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FederatedQueryRequest {
        private List<FederatedSourceSpec> sources;
        private String federatedSql;
        private Integer limit;
    }

    public static final class InMemoryTable {
        public final String alias;
        public final List<String> columns;
        public final List<Map<String, Object>> rows;

        public InMemoryTable(String alias, List<String> columns, List<Map<String, Object>> rows) {
            this.alias = alias;
            this.columns = columns != null ? columns : Collections.emptyList();
            this.rows = rows != null ? rows : Collections.emptyList();
        }
    }

    public Map<String, Object> executeFederatedQuery(SysUser user, FederatedQueryRequest req) {
        long startMs = System.currentTimeMillis();
        if (req == null || req.getSources() == null || req.getSources().isEmpty()) {
            throw new BusinessException("A0400", "跨实例联邦查询至少需要配置 1 个数据源");
        }
        if (req.getSources().size() > MAX_FEDERATED_SOURCES) {
            throw new BusinessException("A0400", "单次跨实例联邦查询最多支持 " + MAX_FEDERATED_SOURCES + " 个数据源");
        }
        if (req.getFederatedSql() == null || req.getFederatedSql().isBlank()) {
            throw new BusinessException("A0400", "联邦查询 SQL 语句不能为空");
        }

        // 先行校验联邦 SQL 必须为单条只读 SELECT
        SqlQueryService.validateReadOnlySql(req.getFederatedSql(), false, "mysql");

        Map<String, InMemoryTable> memTables = new LinkedHashMap<>();
        List<Map<String, Object>> sourceStats = new ArrayList<>();
        Map<String, String> allMaskedCols = new LinkedHashMap<>();

        for (FederatedSourceSpec spec : req.getSources()) {
            if (spec == null || spec.getInstanceId() == null) {
                throw new BusinessException("A0400", "每个联邦数据源均须指定有效的实例 ID");
            }
            String alias = validateIdentifier(spec.getAlias(), "数据源别名").toLowerCase(Locale.ROOT);
            if (memTables.containsKey(alias)) {
                throw new BusinessException("A0400", "联邦数据源别名重复：" + alias);
            }
            DbInstance instance = dbInstanceService.requireInstanceAccess(spec.getInstanceId(), user);
            if (instance.getSupportedOps() != null && !instance.getSupportedOps().isBlank()
                    && !instance.getSupportedOps().contains("支持查询")) {
                throw new BusinessException("A0403", "目标实例【" + instance.getName() + "】未开放只读查询权限");
            }
            String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
            String dbName = validateOptionalIdentifier(spec.getDbName(), "数据库名");
            if (dbName.isEmpty() && instance.getDatabaseName() != null) {
                dbName = validateOptionalIdentifier(instance.getDatabaseName(), "数据库名");
            }
            int sourceLimit = spec.getLimit() != null
                    ? Math.max(1, Math.min(spec.getLimit(), MAX_FEDERATED_SOURCE_ROWS))
                    : 1000;

            String sourceSql = buildSafeSourceQuery(spec.getTableOrSql(), dbName, dbType);
            PulledSourceData pulled = pullBoundedMaskedSource(user, instance, dbName, dbType, sourceSql, sourceLimit);
            memTables.put(alias, new InMemoryTable(alias, pulled.columns, pulled.rows));

            for (Map.Entry<String, String> me : pulled.maskedColumns.entrySet()) {
                allMaskedCols.put(alias + "." + me.getKey(), me.getValue());
            }
            Map<String, Object> stat = new LinkedHashMap<>();
            stat.put("alias", alias);
            stat.put("instanceId", instance.getId());
            stat.put("instanceName", instance.getName());
            stat.put("dbName", dbName);
            stat.put("fetchedRows", pulled.rows.size());
            stat.put("maskedColumns", pulled.maskedColumns);
            sourceStats.add(stat);
        }

        int finalLimit = req.getLimit() != null
                ? Math.max(1, Math.min(req.getLimit(), MAX_FEDERATED_SOURCE_ROWS))
                : 1000;

        Map<String, Object> computed = executeInMemoryFederatedSql(memTables, req.getFederatedSql(), finalLimit);
        computed.put("success", true);
        computed.put("durationMs", System.currentTimeMillis() - startMs);
        computed.put("sourceStats", sourceStats);
        computed.put("maskedColumns", allMaskedCols);
        return computed;
    }

    private String buildSafeSourceQuery(String tableOrSql, String dbName, String dbType) {
        if (tableOrSql == null || tableOrSql.isBlank()) {
            throw new BusinessException("A0400", "数据源表名或查询语句不能为空");
        }
        String trimmed = tableOrSql.trim();
        SqlDialect dialect = toSqlDialect(dbType);
        if (SAFE_IDENTIFIER.matcher(trimmed).matches()) {
            return "SELECT * FROM " + qualifyTable(dbName, trimmed, dialect);
        }
        if (trimmed.matches("^[A-Za-z0-9_$]{1,64}\\.[A-Za-z0-9_$]{1,64}$")) {
            String[] parts = trimmed.split("\\.");
            return "SELECT * FROM " + qualifyTable(parts[0], parts[1], dialect);
        }
        SqlQueryService.validateReadOnlySql(trimmed, false, dbType);
        return SqlQueryService.stripLeadingComments(trimmed);
    }

    private record PulledSourceData(List<String> columns, List<Map<String, Object>> rows, Map<String, String> maskedColumns) {
    }

    private PulledSourceData pullBoundedMaskedSource(SysUser user, DbInstance instance, String dbName,
                                                     String dbType, String sql, int rowLimit) {
        List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                ? dataMaskingRuleService.listActiveRulesForInstance(instance.getId())
                : Collections.emptyList();

        if (!activeRules.isEmpty()) {
            List<SqlMaskingResolver.SideChannelViolation> violations =
                    SqlMaskingResolver.detectSensitiveSideChannelViolations(sql, dbType, dbName, activeRules);
            if (!violations.isEmpty()) {
                SqlMaskingResolver.SideChannelViolation first = violations.get(0);
                throw new BusinessException("A0403",
                        "安全拦截：数据源查询存在针对脱敏列 [" + first.column() + "] 的侧信道风险（" + first.reason() + "）");
            }
        }

        String password = dbInstanceService.resolvePassword(instance);
        boolean hasSlave = instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().isBlank();
        String chosenUrl = hasSlave ? instance.getReadOnlyJdbcUrl().trim() : instance.getJdbcUrl();
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, chosenUrl, dbName);

        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> maskedCols = new LinkedHashMap<>();
        List<SqlMaskingResolver.ResolvedMask> appliedMasks = new ArrayList<>();

        Connection conn;
        try {
            conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC);
        } catch (Exception ex) {
            if (hasSlave) {
                String fallbackUrl = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), dbName);
                try {
                    conn = targetDataSourceManager.getConnection(instance, fallbackUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC);
                } catch (Exception ex2) {
                    throw new BusinessException("A0500", "连接联邦数据源实例「" + instance.getName() + "」失败：" + SqlQueryService.sanitizeDbError(ex2));
                }
            } else {
                throw new BusinessException("A0500", "连接联邦数据源实例「" + instance.getName() + "」失败：" + SqlQueryService.sanitizeDbError(ex));
            }
        }

        try (Connection activeConn = conn) {
            try { activeConn.setReadOnly(true); } catch (Exception ignored) {}
            if (!dbName.isEmpty()) {
                try { activeConn.setCatalog(dbName); } catch (Exception ignored) {}
            }
            try (Statement stmt = activeConn.createStatement()) {
                stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                stmt.setMaxRows(rowLimit);
                try (ResultSet rs = stmt.executeQuery(sql)) {
                    ResultSetMetaData md = rs.getMetaData();
                    int cc = md.getColumnCount();
                    List<SqlMaskingResolver.ResultColumnMeta> colMetas = new ArrayList<>(cc);
                    for (int i = 1; i <= cc; i++) {
                        final int colIdx = i;
                        String lbl = md.getColumnLabel(colIdx);
                        String origCol = safeMeta(() -> md.getColumnName(colIdx));
                        String origTbl = safeMeta(() -> md.getTableName(colIdx));
                        String origSch = safeMeta(() -> md.getSchemaName(colIdx));
                        String display = (lbl != null && !lbl.isBlank()) ? lbl : origCol;
                        if (display == null || display.isBlank()) display = "col_" + colIdx;
                        columns.add(display);
                        colMetas.add(new SqlMaskingResolver.ResultColumnMeta(display, origCol, origTbl, origSch));
                    }

                    Map<Integer, SqlMaskingResolver.ResolvedMask> resolvedMasks =
                            SqlMaskingResolver.resolveColumnMasks(sql, dbType, dbName, activeRules, colMetas);
                    if (!resolvedMasks.isEmpty()) {
                        appliedMasks.addAll(resolvedMasks.values());
                    }

                    while (rs.next() && rows.size() < rowLimit) {
                        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= cc; i++) {
                            String colName = columns.get(i - 1);
                            Object rawObj = rs.getObject(i);
                            SqlMaskingResolver.ResolvedMask mask = resolvedMasks.get(i - 1);
                            if (mask != null && rawObj != null) {
                                String rawStr = String.valueOf(rawObj);
                                String masked = mask.forceFullMask()
                                        ? maskingEngine.mask(rawStr, "FULL", null, null)
                                        : maskingEngine.mask(rawStr, mask.rule().getRuleType(), mask.rule().getCustomRegex(), mask.rule().getCustomReplacement());
                                row.put(colName, masked);
                                maskedCols.put(colName, mask.displayRuleName());
                            } else {
                                row.put(colName, rawObj);
                            }
                        }
                        rows.add(row);
                    }
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("A0500", "拉取数据源「" + instance.getName() + "」结果集失败：" + SqlQueryService.sanitizeDbError(ex));
        }

        if (sensitiveRowBudgetService != null && !rows.isEmpty()) {
            String level = SensitiveRowBudgetService.classifyFromResolvedMasks(appliedMasks);
            sensitiveRowBudgetService.checkAndConsume(user, level, rows.size(), instance.getId(), dbName);
        }

        return new PulledSourceData(columns, rows, maskedCols);
    }

    /**
     * 纯 Java 内存关系型 SQL 执行引擎（零外部依赖，支持 INNER/LEFT/RIGHT/CROSS JOIN + HashJoin、
     * WHERE 过滤、GROUP BY + COUNT/SUM/AVG/MIN/MAX + HAVING、DISTINCT、ORDER BY、LIMIT/OFFSET）
     */
    public static Map<String, Object> executeInMemoryFederatedSql(Map<String, InMemoryTable> tables,
                                                                  String federatedSql,
                                                                  int maxResultRows) {
        SqlQueryService.validateReadOnlySql(federatedSql, false, "mysql");
        List<SQLStatement> stmts = SQLUtils.parseStatements(SqlQueryService.stripLeadingComments(federatedSql), DbType.mysql);
        if (stmts == null || stmts.size() != 1 || !(stmts.get(0) instanceof SQLSelectStatement selectStmt)) {
            throw new BusinessException("A0400", "联邦查询仅支持单条 SELECT 语句");
        }
        SQLSelectQuery query = selectStmt.getSelect().getQuery();
        if (!(query instanceof SQLSelectQueryBlock qb)) {
            throw new BusinessException("A0400", "当前联邦执行引擎仅支持标准单块 SELECT 查询");
        }
        if (qb.getFrom() == null) {
            throw new BusinessException("A0400", "联邦查询必须包含 FROM 数据源别名");
        }

        // 统一将表字典转为大小写无关索引
        Map<String, InMemoryTable> normTables = new LinkedHashMap<>();
        for (Map.Entry<String, InMemoryTable> e : tables.entrySet()) {
            normTables.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }

        // 1. 执行 FROM 与树形 JOIN（优先 Hash Join）
        JoinEvalResult joinRes = evaluateTableSource(qb.getFrom(), normTables);

        // 2. WHERE 谓词过滤
        List<JoinedRow> filtered = new ArrayList<>(joinRes.rows.size());
        SQLExpr where = qb.getWhere();
        for (JoinedRow jr : joinRes.rows) {
            if (where == null || isTruthy(evalRowExpr(where, jr, Collections.emptyMap()))) {
                filtered.add(jr);
            }
        }

        // 3. 检测是否聚合查询（GROUP BY 或 SELECT/HAVING 含聚合函数）
        SQLSelectGroupByClause groupBy = qb.getGroupBy();
        boolean hasGroupBy = groupBy != null && groupBy.getItems() != null && !groupBy.getItems().isEmpty();
        boolean hasAggregate = hasGroupBy || containsAggregateInSelectOrHaving(qb);

        List<SQLSelectItem> selectItems = qb.getSelectList();
        List<String> outColumns = new ArrayList<>();
        List<Map<String, Object>> projectedRows = new ArrayList<>();

        if (hasAggregate) {
            Map<List<Object>, List<JoinedRow>> groups = new LinkedHashMap<>();
            if (hasGroupBy) {
                for (JoinedRow jr : filtered) {
                    List<Object> key = new ArrayList<>(groupBy.getItems().size());
                    for (SQLExpr gExpr : groupBy.getItems()) {
                        key.add(normalizeGroupKeyValue(evalRowExpr(gExpr, jr, Collections.emptyMap())));
                    }
                    groups.computeIfAbsent(key, k -> new ArrayList<>()).add(jr);
                }
            } else {
                groups.put(Collections.emptyList(), filtered);
            }

            List<String> itemNames = resolveSelectItemOutputNames(selectItems, joinRes);
            outColumns.addAll(itemNames);
            SQLExpr having = groupBy != null ? groupBy.getHaving() : null;

            for (List<JoinedRow> groupRows : groups.values()) {
                LinkedHashMap<String, Object> outRow = new LinkedHashMap<>();
                Map<String, Object> aliasValues = new LinkedHashMap<>();
                for (int i = 0; i < selectItems.size(); i++) {
                    SQLSelectItem item = selectItems.get(i);
                    String outName = itemNames.get(i);
                    Object val = evalGroupExpr(item.getExpr(), groupRows, aliasValues);
                    outRow.put(outName, val);
                    aliasValues.put(outName.toLowerCase(Locale.ROOT), val);
                }
                if (having == null || isTruthy(evalGroupExpr(having, groupRows, aliasValues))) {
                    projectedRows.add(outRow);
                }
            }
        } else {
            // 非聚合投影：展开 * 与 alias.*
            List<ExpandedProjection> projections = expandSelectProjections(selectItems, joinRes);
            for (ExpandedProjection p : projections) {
                outColumns.add(p.outputName);
            }
            for (JoinedRow jr : filtered) {
                LinkedHashMap<String, Object> outRow = new LinkedHashMap<>();
                Map<String, Object> aliasValues = new LinkedHashMap<>();
                for (ExpandedProjection p : projections) {
                    Object val = p.directAlias != null
                            ? jr.get(p.directAlias, p.directCol)
                            : evalRowExpr(p.expr, jr, aliasValues);
                    outRow.put(p.outputName, val);
                    aliasValues.put(p.outputName.toLowerCase(Locale.ROOT), val);
                }
                projectedRows.add(outRow);
            }
        }

        // 4. DISTINCT 去重
        if (qb.getDistionOption() == SQLSetQuantifier.DISTINCT) {
            LinkedHashMap<List<Object>, Map<String, Object>> uniq = new LinkedHashMap<>();
            for (Map<String, Object> row : projectedRows) {
                List<Object> key = new ArrayList<>(outColumns.size());
                for (String c : outColumns) key.add(row.get(c));
                uniq.putIfAbsent(key, row);
            }
            projectedRows = new ArrayList<>(uniq.values());
        }

        // 5. ORDER BY 排序
        SQLOrderBy orderBy = qb.getOrderBy() != null ? qb.getOrderBy() : selectStmt.getSelect().getOrderBy();
        if (orderBy != null && orderBy.getItems() != null && !orderBy.getItems().isEmpty()) {
            List<SQLSelectOrderByItem> sortItems = orderBy.getItems();
            projectedRows.sort((r1, r2) -> {
                for (SQLSelectOrderByItem si : sortItems) {
                    Object v1 = resolveProjectedSortValue(si.getExpr(), r1);
                    Object v2 = resolveProjectedSortValue(si.getExpr(), r2);
                    int cmp = compareSqlValues(v1, v2);
                    if (cmp != 0) {
                        return si.getType() == SQLOrderingSpecification.DESC ? -cmp : cmp;
                    }
                }
                return 0;
            });
        }

        // 6. LIMIT / OFFSET 截断
        int offset = 0;
        int effectiveLimit = Math.max(1, Math.min(maxResultRows, MAX_FEDERATED_SOURCE_ROWS));
        SQLLimit sqlLimit = qb.getLimit();
        if (sqlLimit != null) {
            if (sqlLimit.getOffset() != null) {
                Object offVal = evalRowExpr(sqlLimit.getOffset(), JoinedRow.empty(), Collections.emptyMap());
                if (offVal instanceof Number n) offset = Math.max(0, n.intValue());
            }
            if (sqlLimit.getRowCount() != null) {
                Object cntVal = evalRowExpr(sqlLimit.getRowCount(), JoinedRow.empty(), Collections.emptyMap());
                if (cntVal instanceof Number n) {
                    effectiveLimit = Math.min(effectiveLimit, Math.max(0, n.intValue()));
                }
            }
        }

        List<Map<String, Object>> finalRows;
        if (offset >= projectedRows.size()) {
            finalRows = Collections.emptyList();
        } else {
            int endIdx = Math.min(projectedRows.size(), offset + effectiveLimit);
            finalRows = new ArrayList<>(projectedRows.subList(offset, endIdx));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", outColumns);
        out.put("rows", finalRows);
        out.put("totalRows", finalRows.size());
        return out;
    }

    private static final class JoinedRow {
        final LinkedHashMap<String, Map<String, Object>> byAlias;

        JoinedRow(LinkedHashMap<String, Map<String, Object>> byAlias) {
            this.byAlias = byAlias;
        }

        static JoinedRow empty() {
            return new JoinedRow(new LinkedHashMap<>());
        }

        static JoinedRow single(String alias, Map<String, Object> origRow) {
            LinkedHashMap<String, Map<String, Object>> m = new LinkedHashMap<>();
            Map<String, Object> lowerMap = new LinkedHashMap<>();
            if (origRow != null) {
                for (Map.Entry<String, Object> e : origRow.entrySet()) {
                    lowerMap.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
                }
            }
            m.put(alias.toLowerCase(Locale.ROOT), lowerMap);
            return new JoinedRow(m);
        }

        JoinedRow merge(JoinedRow right) {
            LinkedHashMap<String, Map<String, Object>> merged = new LinkedHashMap<>(this.byAlias);
            merged.putAll(right.byAlias);
            return new JoinedRow(merged);
        }

        Object get(String alias, String col) {
            String lcCol = col.toLowerCase(Locale.ROOT);
            if (alias != null && !alias.isBlank()) {
                Map<String, Object> tbl = byAlias.get(alias.toLowerCase(Locale.ROOT));
                return tbl != null ? tbl.get(lcCol) : null;
            }
            for (Map<String, Object> tbl : byAlias.values()) {
                if (tbl != null && tbl.containsKey(lcCol)) {
                    return tbl.get(lcCol);
                }
            }
            return null;
        }
    }

    private record JoinEvalResult(List<JoinedRow> rows, LinkedHashMap<String, List<String>> aliasColumns) {
    }

    private static JoinEvalResult evaluateTableSource(SQLTableSource source, Map<String, InMemoryTable> normTables) {
        if (source instanceof SQLExprTableSource ts) {
            String rawName = stripIdentQuotes(ts.getTableName());
            String tableKey = rawName.toLowerCase(Locale.ROOT);
            InMemoryTable tbl = normTables.get(tableKey);
            if (tbl == null) {
                throw new BusinessException("A0400", "联邦查询引用了未声明的数据源别名：" + rawName);
            }
            String effectiveAlias = (ts.getAlias() != null && !ts.getAlias().isBlank())
                    ? stripIdentQuotes(ts.getAlias()).toLowerCase(Locale.ROOT)
                    : tableKey;
            List<JoinedRow> rows = new ArrayList<>(tbl.rows.size());
            for (Map<String, Object> r : tbl.rows) {
                rows.add(JoinedRow.single(effectiveAlias, r));
            }
            LinkedHashMap<String, List<String>> schema = new LinkedHashMap<>();
            schema.put(effectiveAlias, tbl.columns);
            return new JoinEvalResult(rows, schema);
        }

        if (source instanceof SQLJoinTableSource join) {
            JoinEvalResult left = evaluateTableSource(join.getLeft(), normTables);
            JoinEvalResult right = evaluateTableSource(join.getRight(), normTables);
            SQLJoinTableSource.JoinType jt = join.getJoinType();
            SQLExpr condition = join.getCondition();

            LinkedHashMap<String, List<String>> combinedSchema = new LinkedHashMap<>(left.aliasColumns);
            combinedSchema.putAll(right.aliasColumns);

            List<JoinedRow> out = executeJoin(left, right, jt, condition);
            return new JoinEvalResult(out, combinedSchema);
        }

        throw new BusinessException("A0400", "联邦查询仅支持数据源别名及其 INNER/LEFT/RIGHT/CROSS JOIN 组合");
    }

    private static List<JoinedRow> executeJoin(JoinEvalResult left,
                                               JoinEvalResult right,
                                               SQLJoinTableSource.JoinType joinType,
                                               SQLExpr condition) {
        boolean isLeftOuter = joinType == SQLJoinTableSource.JoinType.LEFT_OUTER_JOIN;
        boolean isRightOuter = joinType == SQLJoinTableSource.JoinType.RIGHT_OUTER_JOIN;

        // 拆解 ON 条件的 AND 子句，提取等值键执行 O(N + M) Hash Join
        List<SQLExpr> conjuncts = new ArrayList<>();
        flattenAndConjuncts(condition, conjuncts);

        List<SQLExpr> leftKeyExprs = new ArrayList<>();
        List<SQLExpr> rightKeyExprs = new ArrayList<>();
        List<SQLExpr> residualExprs = new ArrayList<>();

        Set<String> leftAliases = left.aliasColumns.keySet();
        Set<String> rightAliases = right.aliasColumns.keySet();

        for (SQLExpr c : conjuncts) {
            if (c instanceof SQLBinaryOpExpr bin && bin.getOperator() == SQLBinaryOperator.Equality) {
                Set<String> lRefs = collectReferencedAliases(bin.getLeft());
                Set<String> rRefs = collectReferencedAliases(bin.getRight());
                boolean lInLeft = !lRefs.isEmpty() && leftAliases.containsAll(lRefs);
                boolean rInRight = !rRefs.isEmpty() && rightAliases.containsAll(rRefs);
                boolean lInRight = !lRefs.isEmpty() && rightAliases.containsAll(lRefs);
                boolean rInLeft = !rRefs.isEmpty() && leftAliases.containsAll(rRefs);
                if (lInLeft && rInRight) {
                    leftKeyExprs.add(bin.getLeft());
                    rightKeyExprs.add(bin.getRight());
                    continue;
                }
                if (lInRight && rInLeft) {
                    leftKeyExprs.add(bin.getRight());
                    rightKeyExprs.add(bin.getLeft());
                    continue;
                }
            }
            residualExprs.add(c);
        }

        JoinedRow nullRight = buildNullRow(right.aliasColumns);
        JoinedRow nullLeft = buildNullRow(left.aliasColumns);
        List<JoinedRow> result = new ArrayList<>();

        if (!leftKeyExprs.isEmpty()) {
            // Hash Join
            Map<List<Object>, List<Integer>> hashIndex = new HashMap<>();
            for (int ri = 0; ri < right.rows.size(); ri++) {
                JoinedRow rRow = right.rows.get(ri);
                List<Object> key = evaluateJoinKey(rightKeyExprs, rRow);
                if (key != null) {
                    hashIndex.computeIfAbsent(key, k -> new ArrayList<>()).add(ri);
                }
            }
            boolean[] rightMatched = isRightOuter ? new boolean[right.rows.size()] : null;

            for (JoinedRow lRow : left.rows) {
                List<Object> probeKey = evaluateJoinKey(leftKeyExprs, lRow);
                List<Integer> candidates = probeKey != null ? hashIndex.get(probeKey) : null;
                boolean matchedAny = false;
                if (candidates != null) {
                    for (int ri : candidates) {
                        JoinedRow merged = lRow.merge(right.rows.get(ri));
                        if (matchesAllConjuncts(residualExprs, merged)) {
                            if (result.size() >= MAX_JOIN_INTERMEDIATE_ROWS) {
                                throw new BusinessException("A0400", "联邦 JOIN 中间结果超过安全行数上限（" + MAX_JOIN_INTERMEDIATE_ROWS + "），请补充过滤或关联条件");
                            }
                            result.add(merged);
                            matchedAny = true;
                            if (rightMatched != null) rightMatched[ri] = true;
                        }
                    }
                }
                if (!matchedAny && isLeftOuter) {
                    result.add(lRow.merge(nullRight));
                }
            }
            if (rightMatched != null) {
                for (int ri = 0; ri < right.rows.size(); ri++) {
                    if (!rightMatched[ri]) {
                        result.add(nullLeft.merge(right.rows.get(ri)));
                    }
                }
            }
        } else {
            // 有界 Nested-Loop Join
            boolean[] rightMatched = isRightOuter ? new boolean[right.rows.size()] : null;
            for (JoinedRow lRow : left.rows) {
                boolean matchedAny = false;
                for (int ri = 0; ri < right.rows.size(); ri++) {
                    JoinedRow merged = lRow.merge(right.rows.get(ri));
                    if (matchesAllConjuncts(residualExprs, merged)) {
                        if (result.size() >= MAX_JOIN_INTERMEDIATE_ROWS) {
                            throw new BusinessException("A0400", "联邦关联结果超过安全行数上限（" + MAX_JOIN_INTERMEDIATE_ROWS + "），请补充等值 JOIN 条件");
                        }
                        result.add(merged);
                        matchedAny = true;
                        if (rightMatched != null) rightMatched[ri] = true;
                    }
                }
                if (!matchedAny && isLeftOuter) {
                    result.add(lRow.merge(nullRight));
                }
            }
            if (rightMatched != null) {
                for (int ri = 0; ri < right.rows.size(); ri++) {
                    if (!rightMatched[ri]) {
                        result.add(nullLeft.merge(right.rows.get(ri)));
                    }
                }
            }
        }
        return result;
    }

    private static JoinedRow buildNullRow(LinkedHashMap<String, List<String>> aliasCols) {
        LinkedHashMap<String, Map<String, Object>> m = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : aliasCols.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (String c : e.getValue()) {
                row.put(c.toLowerCase(Locale.ROOT), null);
            }
            m.put(e.getKey(), row);
        }
        return new JoinedRow(m);
    }

    private static List<Object> evaluateJoinKey(List<SQLExpr> keyExprs, JoinedRow row) {
        List<Object> key = new ArrayList<>(keyExprs.size());
        for (SQLExpr expr : keyExprs) {
            Object v = evalRowExpr(expr, row, Collections.emptyMap());
            if (v == null) {
                return null; // SQL 语义：NULL != NULL
            }
            key.add(normalizeJoinKeyValue(v));
        }
        return key;
    }

    private static Object normalizeJoinKeyValue(Object v) {
        BigDecimal bd = tryToBigDecimal(v);
        if (bd != null) {
            return bd.stripTrailingZeros();
        }
        return String.valueOf(v);
    }

    private static Object normalizeGroupKeyValue(Object v) {
        if (v == null) return "__NULL__";
        BigDecimal bd = tryToBigDecimal(v);
        return bd != null ? bd.stripTrailingZeros() : String.valueOf(v);
    }

    private static boolean matchesAllConjuncts(List<SQLExpr> conjuncts, JoinedRow row) {
        for (SQLExpr c : conjuncts) {
            if (!isTruthy(evalRowExpr(c, row, Collections.emptyMap()))) {
                return false;
            }
        }
        return true;
    }

    private static void flattenAndConjuncts(SQLExpr expr, List<SQLExpr> out) {
        if (expr == null) return;
        if (expr instanceof SQLBinaryOpExpr bin && bin.getOperator() == SQLBinaryOperator.BooleanAnd) {
            flattenAndConjuncts(bin.getLeft(), out);
            flattenAndConjuncts(bin.getRight(), out);
        } else {
            out.add(expr);
        }
    }

    private static Set<String> collectReferencedAliases(SQLExpr expr) {
        Set<String> aliases = new HashSet<>();
        if (expr == null) return aliases;
        expr.accept(new com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLPropertyExpr prop) {
                if (prop.getOwner() instanceof SQLIdentifierExpr id) {
                    aliases.add(stripIdentQuotes(id.getName()).toLowerCase(Locale.ROOT));
                }
                return false;
            }
        });
        return aliases;
    }

    private static boolean containsAggregateInSelectOrHaving(SQLSelectQueryBlock qb) {
        final boolean[] found = {false};
        com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter detector = new com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLAggregateExpr x) {
                found[0] = true;
                return false;
            }
        };
        for (SQLSelectItem item : qb.getSelectList()) {
            if (item.getExpr() != null) item.getExpr().accept(detector);
            if (found[0]) return true;
        }
        if (qb.getGroupBy() != null && qb.getGroupBy().getHaving() != null) {
            qb.getGroupBy().getHaving().accept(detector);
        }
        return found[0];
    }

    private record ExpandedProjection(String outputName, String directAlias, String directCol, SQLExpr expr) {
    }

    private static List<ExpandedProjection> expandSelectProjections(List<SQLSelectItem> items, JoinEvalResult joinRes) {
        List<ExpandedProjection> out = new ArrayList<>();
        Set<String> usedNames = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            SQLSelectItem item = items.get(i);
            SQLExpr expr = item.getExpr();
            if (expr instanceof SQLAllColumnExpr) {
                for (Map.Entry<String, List<String>> ae : joinRes.aliasColumns.entrySet()) {
                    for (String col : ae.getValue()) {
                        String name = uniqueName(col, ae.getKey(), usedNames);
                        out.add(new ExpandedProjection(name, ae.getKey(), col, null));
                    }
                }
            } else if (expr instanceof SQLPropertyExpr prop && "*".equals(prop.getName())) {
                String alias = stripIdentQuotes(prop.getOwnernName()).toLowerCase(Locale.ROOT);
                List<String> cols = joinRes.aliasColumns.getOrDefault(alias, Collections.emptyList());
                for (String col : cols) {
                    String name = uniqueName(col, alias, usedNames);
                    out.add(new ExpandedProjection(name, alias, col, null));
                }
            } else {
                String rawName = resolveSelectItemName(item, i);
                String name = uniqueName(rawName, null, usedNames);
                out.add(new ExpandedProjection(name, null, null, expr));
            }
        }
        return out;
    }

    private static List<String> resolveSelectItemOutputNames(List<SQLSelectItem> items, JoinEvalResult joinRes) {
        List<String> names = new ArrayList<>(items.size());
        Set<String> used = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            names.add(uniqueName(resolveSelectItemName(items.get(i), i), null, used));
        }
        return names;
    }

    private static String resolveSelectItemName(SQLSelectItem item, int idx) {
        if (item.getAlias() != null && !item.getAlias().isBlank()) {
            return stripIdentQuotes(item.getAlias());
        }
        SQLExpr expr = item.getExpr();
        if (expr instanceof SQLIdentifierExpr id) return stripIdentQuotes(id.getName());
        if (expr instanceof SQLPropertyExpr prop) return stripIdentQuotes(prop.getName());
        if (expr != null) return expr.toString().replace("`", "");
        return "col_" + (idx + 1);
    }

    private static String uniqueName(String base, String prefixIfCollision, Set<String> used) {
        String candidate = base;
        if (used.contains(candidate.toLowerCase(Locale.ROOT)) && prefixIfCollision != null) {
            candidate = prefixIfCollision + "_" + base;
        }
        int suffix = 2;
        while (used.contains(candidate.toLowerCase(Locale.ROOT))) {
            candidate = base + "_" + (suffix++);
        }
        used.add(candidate.toLowerCase(Locale.ROOT));
        return candidate;
    }

    private static Object evalGroupExpr(SQLExpr expr, List<JoinedRow> groupRows, Map<String, Object> aliasValues) {
        if (expr == null) return null;
        if (expr instanceof SQLAggregateExpr agg) {
            return evalAggregate(agg, groupRows);
        }
        if (expr instanceof SQLBinaryOpExpr bin) {
            return evalBinaryOp(bin.getOperator(),
                    evalGroupExpr(bin.getLeft(), groupRows, aliasValues),
                    evalGroupExpr(bin.getRight(), groupRows, aliasValues));
        }
        if (expr instanceof SQLNotExpr notExpr) {
            return !isTruthy(evalGroupExpr(notExpr.getExpr(), groupRows, aliasValues));
        }
        if (expr instanceof SQLMethodInvokeExpr fn) {
            List<Object> args = new ArrayList<>();
            if (fn.getArguments() != null) {
                for (SQLExpr a : fn.getArguments()) {
                    args.add(evalGroupExpr(a, groupRows, aliasValues));
                }
            }
            return evalScalarFunction(fn.getMethodName(), args);
        }
        if (expr instanceof SQLIdentifierExpr id) {
            String name = stripIdentQuotes(id.getName()).toLowerCase(Locale.ROOT);
            if (aliasValues.containsKey(name)) {
                return aliasValues.get(name);
            }
        }
        JoinedRow sample = groupRows.isEmpty() ? JoinedRow.empty() : groupRows.get(0);
        return evalRowExpr(expr, sample, aliasValues);
    }

    private static Object evalAggregate(SQLAggregateExpr agg, List<JoinedRow> groupRows) {
        String fn = agg.getMethodName() != null ? agg.getMethodName().trim().toUpperCase(Locale.ROOT) : "";
        boolean distinct = agg.getOption() == SQLAggregateOption.DISTINCT;
        List<SQLExpr> args = agg.getArguments();
        SQLExpr arg0 = (args != null && !args.isEmpty()) ? args.get(0) : null;

        if ("COUNT".equals(fn)) {
            if (arg0 == null || arg0 instanceof SQLAllColumnExpr) {
                return (long) groupRows.size();
            }
            if (distinct) {
                Set<Object> seen = new HashSet<>();
                for (JoinedRow r : groupRows) {
                    Object v = evalRowExpr(arg0, r, Collections.emptyMap());
                    if (v != null) seen.add(normalizeGroupKeyValue(v));
                }
                return (long) seen.size();
            }
            long cnt = 0L;
            for (JoinedRow r : groupRows) {
                if (evalRowExpr(arg0, r, Collections.emptyMap()) != null) cnt++;
            }
            return cnt;
        }

        List<Object> values = new ArrayList<>();
        Set<Object> distinctSeen = distinct ? new HashSet<>() : null;
        for (JoinedRow r : groupRows) {
            Object v = evalRowExpr(arg0, r, Collections.emptyMap());
            if (v == null) continue;
            if (distinctSeen != null && !distinctSeen.add(normalizeGroupKeyValue(v))) continue;
            values.add(v);
        }
        if (values.isEmpty()) return null;

        return switch (fn) {
            case "SUM" -> {
                BigDecimal sum = BigDecimal.ZERO;
                for (Object v : values) {
                    BigDecimal bd = tryToBigDecimal(v);
                    if (bd != null) sum = sum.add(bd);
                }
                yield normalizeNumericResult(sum);
            }
            case "AVG" -> {
                BigDecimal sum = BigDecimal.ZERO;
                int numericCnt = 0;
                for (Object v : values) {
                    BigDecimal bd = tryToBigDecimal(v);
                    if (bd != null) {
                        sum = sum.add(bd);
                        numericCnt++;
                    }
                }
                yield numericCnt == 0 ? null : normalizeNumericResult(sum.divide(BigDecimal.valueOf(numericCnt), 4, RoundingMode.HALF_UP));
            }
            case "MIN" -> {
                Object min = values.get(0);
                for (int i = 1; i < values.size(); i++) {
                    if (compareSqlValues(values.get(i), min) < 0) min = values.get(i);
                }
                yield min;
            }
            case "MAX" -> {
                Object max = values.get(0);
                for (int i = 1; i < values.size(); i++) {
                    if (compareSqlValues(values.get(i), max) > 0) max = values.get(i);
                }
                yield max;
            }
            default -> throw new BusinessException("A0400", "联邦引擎暂不支持聚合函数：" + fn);
        };
    }

    private static Object evalRowExpr(SQLExpr expr, JoinedRow row, Map<String, Object> aliasValues) {
        if (expr == null || expr instanceof SQLNullExpr) return null;
        if (expr instanceof SQLCharExpr s) return s.getText();
        if (expr instanceof SQLNCharExpr s) return s.getText();
        if (expr instanceof SQLIntegerExpr i) return i.getNumber();
        if (expr instanceof SQLNumberExpr n) return n.getNumber();
        if (expr instanceof SQLBooleanExpr b) return b.getBooleanValue();
        if (expr instanceof SQLPropertyExpr prop) {
            String alias = stripIdentQuotes(prop.getOwnernName());
            String col = stripIdentQuotes(prop.getName());
            return row.get(alias, col);
        }
        if (expr instanceof SQLIdentifierExpr id) {
            String name = stripIdentQuotes(id.getName());
            if ("true".equalsIgnoreCase(name)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(name)) return Boolean.FALSE;
            if ("null".equalsIgnoreCase(name)) return null;
            if (aliasValues.containsKey(name.toLowerCase(Locale.ROOT))) {
                return aliasValues.get(name.toLowerCase(Locale.ROOT));
            }
            return row.get(null, name);
        }
        if (expr instanceof SQLNotExpr notExpr) {
            return !isTruthy(evalRowExpr(notExpr.getExpr(), row, aliasValues));
        }
        if (expr instanceof SQLUnaryExpr unary) {
            Object val = evalRowExpr(unary.getExpr(), row, aliasValues);
            if (unary.getOperator() == SQLUnaryOperator.Not) return !isTruthy(val);
            BigDecimal bd = tryToBigDecimal(val);
            if (bd != null && unary.getOperator() == SQLUnaryOperator.Negative) {
                return normalizeNumericResult(bd.negate());
            }
            return val;
        }
        if (expr instanceof SQLBetweenExpr between) {
            Object test = evalRowExpr(between.getTestExpr(), row, aliasValues);
            Object begin = evalRowExpr(between.getBeginExpr(), row, aliasValues);
            Object end = evalRowExpr(between.getEndExpr(), row, aliasValues);
            if (test == null || begin == null || end == null) return false;
            boolean inRange = compareSqlValues(test, begin) >= 0 && compareSqlValues(test, end) <= 0;
            return between.isNot() ? !inRange : inRange;
        }
        if (expr instanceof SQLInListExpr inList) {
            Object target = evalRowExpr(inList.getExpr(), row, aliasValues);
            if (target == null) return false;
            boolean matched = false;
            for (SQLExpr item : inList.getTargetList()) {
                Object candidate = evalRowExpr(item, row, aliasValues);
                if (candidate != null && compareSqlValues(target, candidate) == 0) {
                    matched = true;
                    break;
                }
            }
            return inList.isNot() ? !matched : matched;
        }
        if (expr instanceof SQLCaseExpr caseExpr) {
            Object base = caseExpr.getValueExpr() != null ? evalRowExpr(caseExpr.getValueExpr(), row, aliasValues) : null;
            for (SQLCaseExpr.Item it : caseExpr.getItems()) {
                boolean hit = caseExpr.getValueExpr() != null
                        ? (base != null && compareSqlValues(base, evalRowExpr(it.getConditionExpr(), row, aliasValues)) == 0)
                        : isTruthy(evalRowExpr(it.getConditionExpr(), row, aliasValues));
                if (hit) {
                    return evalRowExpr(it.getValueExpr(), row, aliasValues);
                }
            }
            return caseExpr.getElseExpr() != null ? evalRowExpr(caseExpr.getElseExpr(), row, aliasValues) : null;
        }
        if (expr instanceof SQLBinaryOpExpr bin) {
            SQLBinaryOperator op = bin.getOperator();
            if (op == SQLBinaryOperator.BooleanAnd) {
                return isTruthy(evalRowExpr(bin.getLeft(), row, aliasValues))
                        && isTruthy(evalRowExpr(bin.getRight(), row, aliasValues));
            }
            if (op == SQLBinaryOperator.BooleanOr) {
                return isTruthy(evalRowExpr(bin.getLeft(), row, aliasValues))
                        || isTruthy(evalRowExpr(bin.getRight(), row, aliasValues));
            }
            Object l = evalRowExpr(bin.getLeft(), row, aliasValues);
            Object r = evalRowExpr(bin.getRight(), row, aliasValues);
            return evalBinaryOp(op, l, r);
        }
        if (expr instanceof SQLMethodInvokeExpr fn) {
            List<Object> args = new ArrayList<>();
            if (fn.getArguments() != null) {
                for (SQLExpr a : fn.getArguments()) {
                    args.add(evalRowExpr(a, row, aliasValues));
                }
            }
            return evalScalarFunction(fn.getMethodName(), args);
        }
        return null;
    }

    private static Object evalBinaryOp(SQLBinaryOperator op, Object l, Object r) {
        if (op == SQLBinaryOperator.Is) {
            return r == null ? (l == null) : Objects.equals(l, r);
        }
        if (op == SQLBinaryOperator.IsNot) {
            return r == null ? (l != null) : !Objects.equals(l, r);
        }
        if (op == SQLBinaryOperator.BooleanAnd) return isTruthy(l) && isTruthy(r);
        if (op == SQLBinaryOperator.BooleanOr) return isTruthy(l) || isTruthy(r);

        if (op == SQLBinaryOperator.Like || op == SQLBinaryOperator.NotLike
                || op == SQLBinaryOperator.ILike || op == SQLBinaryOperator.NotILike) {
            if (l == null || r == null) return false;
            boolean ignoreCase = op == SQLBinaryOperator.ILike || op == SQLBinaryOperator.NotILike;
            boolean matched = sqlLikeMatch(String.valueOf(l), String.valueOf(r), ignoreCase);
            return (op == SQLBinaryOperator.NotLike || op == SQLBinaryOperator.NotILike) ? !matched : matched;
        }

        if (op == SQLBinaryOperator.Equality) return l != null && r != null && compareSqlValues(l, r) == 0;
        if (op == SQLBinaryOperator.NotEqual || op == SQLBinaryOperator.LessThanOrGreater) {
            return l != null && r != null && compareSqlValues(l, r) != 0;
        }
        if (op == SQLBinaryOperator.LessThan) return l != null && r != null && compareSqlValues(l, r) < 0;
        if (op == SQLBinaryOperator.LessThanOrEqual) return l != null && r != null && compareSqlValues(l, r) <= 0;
        if (op == SQLBinaryOperator.GreaterThan) return l != null && r != null && compareSqlValues(l, r) > 0;
        if (op == SQLBinaryOperator.GreaterThanOrEqual) return l != null && r != null && compareSqlValues(l, r) >= 0;

        BigDecimal bl = tryToBigDecimal(l);
        BigDecimal br = tryToBigDecimal(r);
        if (bl != null && br != null) {
            return switch (op) {
                case Add -> normalizeNumericResult(bl.add(br));
                case Subtract -> normalizeNumericResult(bl.subtract(br));
                case Multiply -> normalizeNumericResult(bl.multiply(br));
                case Divide -> br.signum() == 0 ? null : normalizeNumericResult(bl.divide(br, 6, RoundingMode.HALF_UP));
                case Modulus -> br.signum() == 0 ? null : normalizeNumericResult(bl.remainder(br));
                default -> null;
            };
        }
        return null;
    }

    private static Object evalScalarFunction(String fnName, List<Object> args) {
        if (fnName == null) return null;
        return switch (fnName.trim().toUpperCase(Locale.ROOT)) {
            case "COALESCE", "IFNULL", "NVL" -> {
                for (Object a : args) {
                    if (a != null) yield a;
                }
                yield null;
            }
            case "LOWER" -> args.isEmpty() || args.get(0) == null ? null : String.valueOf(args.get(0)).toLowerCase(Locale.ROOT);
            case "UPPER" -> args.isEmpty() || args.get(0) == null ? null : String.valueOf(args.get(0)).toUpperCase(Locale.ROOT);
            case "TRIM" -> args.isEmpty() || args.get(0) == null ? null : String.valueOf(args.get(0)).trim();
            case "LENGTH", "CHAR_LENGTH" -> args.isEmpty() || args.get(0) == null ? null : String.valueOf(args.get(0)).length();
            case "CONCAT" -> {
                StringBuilder sb = new StringBuilder();
                for (Object a : args) {
                    if (a != null) sb.append(a);
                }
                yield sb.toString();
            }
            case "ABS" -> {
                BigDecimal bd = args.isEmpty() ? null : tryToBigDecimal(args.get(0));
                yield bd != null ? normalizeNumericResult(bd.abs()) : null;
            }
            case "ROUND" -> {
                BigDecimal bd = args.isEmpty() ? null : tryToBigDecimal(args.get(0));
                int scale = args.size() >= 2 && tryToBigDecimal(args.get(1)) != null
                        ? Math.max(0, Math.min(tryToBigDecimal(args.get(1)).intValue(), 10))
                        : 0;
                yield bd != null ? normalizeNumericResult(bd.setScale(scale, RoundingMode.HALF_UP)) : null;
            }
            default -> null;
        };
    }

    private static Object resolveProjectedSortValue(SQLExpr expr, Map<String, Object> row) {
        if (expr instanceof SQLIdentifierExpr id) {
            String key = stripIdentQuotes(id.getName());
            for (Map.Entry<String, Object> e : row.entrySet()) {
                if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
            }
        } else if (expr instanceof SQLPropertyExpr prop) {
            String key = stripIdentQuotes(prop.getName());
            for (Map.Entry<String, Object> e : row.entrySet()) {
                if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
            }
        } else if (expr instanceof SQLIntegerExpr idxExpr) {
            int pos = idxExpr.getNumber().intValue() - 1;
            if (pos >= 0 && pos < row.size()) {
                return new ArrayList<>(row.values()).get(pos);
            }
        }
        String strKey = expr != null ? expr.toString().replace("`", "") : "";
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey().equalsIgnoreCase(strKey)) return e.getValue();
        }
        return null;
    }

    private static boolean sqlLikeMatch(String value, String pattern, boolean ignoreCase) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '%') regex.append(".*");
            else if (c == '_') regex.append('.');
            else regex.append(Pattern.quote(String.valueOf(c)));
        }
        regex.append("$");
        int flags = Pattern.DOTALL | (ignoreCase ? Pattern.CASE_INSENSITIVE : 0);
        return Pattern.compile(regex.toString(), flags).matcher(value).matches();
    }

    private static int compareSqlValues(Object a, Object b) {
        if (a == b) return 0;
        if (a == null) return 1; // NULLS LAST
        if (b == null) return -1;
        BigDecimal da = tryToBigDecimal(a);
        BigDecimal db = tryToBigDecimal(b);
        if (da != null && db != null) {
            return da.compareTo(db);
        }
        return String.valueOf(a).compareTo(String.valueOf(b));
    }

    private static BigDecimal tryToBigDecimal(Object v) {
        if (v == null || v instanceof Boolean) return null;
        if (v instanceof BigDecimal bd) return bd;
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return null;
            return new BigDecimal(n.toString());
        }
        if (v instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.matches("^-?\\d+(?:\\.\\d+)?$")) {
                try {
                    return new BigDecimal(trimmed);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    private static Number normalizeNumericResult(BigDecimal bd) {
        BigDecimal stripped = bd.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            try {
                return stripped.longValueExact();
            } catch (ArithmeticException ignored) {
                return stripped;
            }
        }
        return stripped.doubleValue();
    }

    private static boolean isTruthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.doubleValue() != 0.0;
        return !"false".equalsIgnoreCase(String.valueOf(v)) && !"0".equals(String.valueOf(v));
    }

    private static String stripIdentQuotes(String raw) {
        if (raw == null) return "";
        return raw.trim().replace("`", "").replace("\"", "");
    }

    // =========================================================================
    // Flagship #4 — 分区表全生命周期自动预建与清理 + 每日定时巡检
    // =========================================================================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PartitionPolicySaveRequest {
        private Long id;
        private String policyName;
        private Long instanceId;
        private String dbName;
        private String tableName;
        private String partitionColumn;
        private String granularity;
        private Integer advanceCount;
        private Integer retentionCount;
        private Object dropExpired;
        private String cronExpr;
        private Object enabled;
    }

    public List<PartitionLifecyclePolicy> listPartitionPolicies(SysUser user, Long instanceId) {
        String tenantId = resolveTenantId(user);
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
        }
        QueryWrapper<PartitionLifecyclePolicy> qw = new QueryWrapper<PartitionLifecyclePolicy>()
                .eq("tenant_id", tenantId)
                .orderByDesc("id");
        if (instanceId != null) {
            qw.eq("instance_id", instanceId);
        }
        List<PartitionLifecyclePolicy> rows = partitionPolicyMapper.selectList(qw);
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }
        Map<Long, String> visibleNames = buildVisibleInstanceNameMap(user);
        List<PartitionLifecyclePolicy> out = new ArrayList<>();
        for (PartitionLifecyclePolicy p : rows) {
            if (p == null) continue;
            if (instanceId == null && p.getInstanceId() != null && !visibleNames.containsKey(p.getInstanceId())) {
                continue;
            }
            p.setInstanceName(visibleNames.getOrDefault(p.getInstanceId(), "#" + p.getInstanceId()));
            out.add(p);
        }
        return out;
    }

    public PartitionLifecyclePolicy savePartitionPolicy(SysUser user, PartitionPolicySaveRequest req) {
        if (req == null || req.getInstanceId() == null) {
            throw new BusinessException("A0400", "分区策略必须绑定有效的目标数据库实例");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(req.getInstanceId(), user);
        String tenantId = resolveTenantId(user);

        String policyName = req.getPolicyName() != null ? req.getPolicyName().trim() : "";
        if (policyName.isEmpty() || policyName.length() > 128) {
            throw new BusinessException("A0400", "策略名称不能为空且长度不能超过 128 字符");
        }
        String dbName = validateIdentifier(req.getDbName(), "数据库名");
        String tableName = validateIdentifier(req.getTableName(), "表名");
        String partCol = validateIdentifier(
                req.getPartitionColumn() != null && !req.getPartitionColumn().isBlank() ? req.getPartitionColumn() : "created_at",
                "分区键列名");
        String granularity = normalizeGranularity(req.getGranularity());
        int advanceCount = req.getAdvanceCount() != null ? Math.max(1, Math.min(req.getAdvanceCount(), 36)) : 3;
        int retentionCount = req.getRetentionCount() != null ? Math.max(1, Math.min(req.getRetentionCount(), 365)) : 12;
        int dropExpired = toIntFlag(req.getDropExpired(), 0);
        int enabled = toIntFlag(req.getEnabled(), 1);
        String cronExpr = (req.getCronExpr() != null && !req.getCronExpr().isBlank()) ? req.getCronExpr().trim() : "0 15 2 * * ?";
        Date now = new Date();

        if (req.getId() != null) {
            PartitionLifecyclePolicy existing = partitionPolicyMapper.selectOne(new QueryWrapper<PartitionLifecyclePolicy>()
                    .eq("id", req.getId())
                    .eq("tenant_id", tenantId)
                    .last("LIMIT 1"));
            if (existing == null) {
                throw new BusinessException("A0404", "待更新的分区策略不存在或无权访问");
            }
            existing.setPolicyName(policyName);
            existing.setInstanceId(instance.getId());
            existing.setDbName(dbName);
            existing.setTableName(tableName);
            existing.setPartitionColumn(partCol);
            existing.setGranularity(granularity);
            existing.setAdvanceCount(advanceCount);
            existing.setRetentionCount(retentionCount);
            existing.setDropExpired(dropExpired);
            existing.setCronExpr(cronExpr);
            existing.setEnabled(enabled);
            existing.setUpdatedAt(now);
            partitionPolicyMapper.updateById(existing);
            existing.setInstanceName(instance.getName());
            return existing;
        }

        PartitionLifecyclePolicy entity = PartitionLifecyclePolicy.builder()
                .tenantId(tenantId)
                .policyName(policyName)
                .instanceId(instance.getId())
                .dbName(dbName)
                .tableName(tableName)
                .partitionColumn(partCol)
                .granularity(granularity)
                .advanceCount(advanceCount)
                .retentionCount(retentionCount)
                .dropExpired(dropExpired)
                .cronExpr(cronExpr)
                .enabled(enabled)
                .createdBy(user != null ? user.getId() : null)
                .createdAt(now)
                .updatedAt(now)
                .instanceName(instance.getName())
                .build();
        partitionPolicyMapper.insert(entity);
        return entity;
    }

    public void deletePartitionPolicy(SysUser user, Long id) {
        if (id == null) {
            throw new BusinessException("A0400", "分区策略 ID 不能为空");
        }
        String tenantId = resolveTenantId(user);
        PartitionLifecyclePolicy existing = partitionPolicyMapper.selectOne(new QueryWrapper<PartitionLifecyclePolicy>()
                .eq("id", id)
                .eq("tenant_id", tenantId)
                .last("LIMIT 1"));
        if (existing == null) {
            throw new BusinessException("A0404", "分区策略不存在或无权删除");
        }
        dbInstanceService.requireInstanceAccess(existing.getInstanceId(), user);
        partitionPolicyMapper.deleteById(id);
    }

    public Map<String, Object> runPartitionPolicy(SysUser user, Long policyId, boolean dryRun) {
        if (policyId == null) {
            throw new BusinessException("A0400", "分区策略 ID 不能为空");
        }
        String tenantId = resolveTenantId(user);
        PartitionLifecyclePolicy policy = partitionPolicyMapper.selectOne(new QueryWrapper<PartitionLifecyclePolicy>()
                .eq("id", policyId)
                .eq("tenant_id", tenantId)
                .last("LIMIT 1"));
        if (policy == null) {
            throw new BusinessException("A0404", "分区策略不存在或无权访问");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(policy.getInstanceId(), user);
        return executePartitionPolicyInternal(policy, instance, dryRun);
    }

    /**
     * 每日凌晨 02:15 自动巡检并执行已启用的分区表预建与过期清理策略
     */
    @Scheduled(cron = "0 15 2 * * ?")
    public void scheduledPartitionLifecycleMaintenance() {
        List<PartitionLifecyclePolicy> policies;
        try {
            policies = partitionPolicyMapper.selectList(new QueryWrapper<PartitionLifecyclePolicy>().eq("enabled", 1));
        } catch (Exception e) {
            log.debug("定时巡检分区策略加载跳过: {}", e.getMessage());
            return;
        }
        if (policies == null || policies.isEmpty()) {
            return;
        }
        for (PartitionLifecyclePolicy policy : policies) {
            String prevTenant = TenantContextHolder.peekTenantId();
            try {
                TenantContextHolder.setTenantId(policy.getTenantId() != null ? policy.getTenantId() : "1");
                DbInstance instance = dbInstanceMapper.selectById(policy.getInstanceId());
                if (instance == null || "DISABLED".equalsIgnoreCase(instance.getStatus())) {
                    continue;
                }
                executePartitionPolicyInternal(policy, instance, false);
            } catch (Exception ex) {
                log.warn("定时执行分区策略 #{} ({}) 异常: {}", policy.getId(), policy.getPolicyName(), ex.getMessage());
            } finally {
                TenantContextHolder.setTenantId(prevTenant);
            }
        }
    }

    private Map<String, Object> executePartitionPolicyInternal(PartitionLifecyclePolicy policy,
                                                               DbInstance instance,
                                                               boolean dryRun) {
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        Set<String> existingPartitions = new LinkedHashSet<>();
        boolean connected = false;
        String password = dbInstanceService.resolvePassword(instance);
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), policy.getDbName());

        List<String> executedDdls = new ArrayList<>();
        String status;
        String summary;
        Map<String, Object> plan;

        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            connected = true;
            existingPartitions.addAll(queryExistingPartitions(conn, dbType, policy.getDbName(), policy.getTableName()));
            plan = planPartitionMaintenance(
                    dbType, policy.getDbName(), policy.getTableName(), policy.getPartitionColumn(),
                    policy.getGranularity(),
                    policy.getAdvanceCount() != null ? policy.getAdvanceCount() : 3,
                    policy.getRetentionCount() != null ? policy.getRetentionCount() : 12,
                    policy.getDropExpired() != null && policy.getDropExpired() == 1,
                    existingPartitions,
                    LocalDate.now());

            @SuppressWarnings("unchecked")
            List<String> createDdls = (List<String>) plan.get("plannedCreateDdls");
            @SuppressWarnings("unchecked")
            List<String> dropDdls = (List<String>) plan.get("plannedDropDdls");

            if (dryRun) {
                status = "DRY_RUN_OK";
                summary = "预演完成：待预建 " + createDdls.size() + " 个分区，待卸载过期分区 " + dropDdls.size() + " 个";
            } else {
                try (Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(30);
                    for (String ddl : createDdls) {
                        stmt.execute(ddl);
                        executedDdls.add(ddl);
                    }
                    for (String ddl : dropDdls) {
                        stmt.execute(ddl);
                        executedDdls.add(ddl);
                    }
                }
                status = "SUCCESS";
                summary = "执行成功：已预建 " + createDdls.size() + " 个未来分区，已卸载 " + dropDdls.size() + " 个过期分区";
            }
        } catch (Exception ex) {
            plan = planPartitionMaintenance(
                    dbType, policy.getDbName(), policy.getTableName(), policy.getPartitionColumn(),
                    policy.getGranularity(),
                    policy.getAdvanceCount() != null ? policy.getAdvanceCount() : 3,
                    policy.getRetentionCount() != null ? policy.getRetentionCount() : 12,
                    policy.getDropExpired() != null && policy.getDropExpired() == 1,
                    existingPartitions,
                    LocalDate.now());
            status = dryRun ? "DRY_RUN_OFFLINE" : "DEGRADED";
            summary = (connected ? "分区维护执行异常：" : "目标实例当前不可达，已输出计划 DDL 供人工核查：") + SqlQueryService.sanitizeDbError(ex);
        }

        policy.setLastRunStatus(status);
        policy.setLastRunSummary(truncate(summary, 1000));
        policy.setLastRunAt(new Date());
        policy.setUpdatedAt(new Date());
        try {
            partitionPolicyMapper.updateById(policy);
        } catch (Exception ignored) {
        }

        Map<String, Object> result = new LinkedHashMap<>(plan);
        result.put("policyId", policy.getId());
        result.put("policyName", policy.getPolicyName());
        result.put("dryRun", dryRun);
        result.put("connected", connected);
        result.put("executedDdls", executedDdls);
        result.put("status", status);
        result.put("summary", summary);
        return result;
    }

    /**
     * 纯函数计算未来 advanceCount 个 RANGE 分区边界与过期分区清理 DDL（支持 MySQL / PostgreSQL 方言）
     */
    public static Map<String, Object> planPartitionMaintenance(String dbType,
                                                               String dbName,
                                                               String tableName,
                                                               String partitionColumn,
                                                               String granularity,
                                                               int advanceCount,
                                                               int retentionCount,
                                                               boolean dropExpired,
                                                               Collection<String> existingPartitions,
                                                               LocalDate referenceDate) {
        String safeDb = validateIdentifier(dbName, "数据库名");
        String safeTable = validateIdentifier(tableName, "表名");
        validateIdentifier(partitionColumn != null && !partitionColumn.isBlank() ? partitionColumn : "created_at", "分区列");
        String gran = normalizeGranularity(granularity);
        int adv = Math.max(1, Math.min(advanceCount, 36));
        int ret = Math.max(1, Math.min(retentionCount, 365));
        LocalDate ref = referenceDate != null ? referenceDate : LocalDate.now();
        boolean isPg = "postgresql".equalsIgnoreCase(dbType) || "postgres".equalsIgnoreCase(dbType)
                || "opengauss".equalsIgnoreCase(dbType) || "kingbase".equalsIgnoreCase(dbType);

        Set<String> existingLower = new HashSet<>();
        boolean hasPmax = false;
        String pmaxExactName = "pmax";
        if (existingPartitions != null) {
            for (String ep : existingPartitions) {
                if (ep != null && !ep.isBlank()) {
                    String lc = ep.trim().toLowerCase(Locale.ROOT);
                    existingLower.add(lc);
                    if (lc.equals("pmax") || lc.equals("p_max") || lc.equals("maxvalue")) {
                        hasPmax = true;
                        pmaxExactName = ep.trim();
                    }
                }
            }
        }

        List<Map<String, Object>> plannedPartitions = new ArrayList<>();
        List<String> createDdls = new ArrayList<>();
        List<String> skippedExisting = new ArrayList<>();

        for (int i = 0; i <= adv; i++) {
            LocalDate startDate;
            LocalDate endDate;
            String partName;

            if ("DAILY".equals(gran)) {
                startDate = ref.plusDays(i);
                endDate = startDate.plusDays(1);
                partName = "p" + startDate.format(FMT_YYYYMMDD);
            } else if ("QUARTERLY".equals(gran)) {
                int qMonth = ((ref.getMonthValue() - 1) / 3) * 3 + 1;
                startDate = LocalDate.of(ref.getYear(), qMonth, 1).plusMonths(i * 3L);
                endDate = startDate.plusMonths(3);
                int qNum = ((startDate.getMonthValue() - 1) / 3) + 1;
                partName = "p" + startDate.getYear() + "q" + qNum;
            } else {
                YearMonth ym = YearMonth.from(ref).plusMonths(i);
                startDate = ym.atDay(1);
                endDate = ym.plusMonths(1).atDay(1);
                partName = "p" + ym.format(FMT_YYYYMM);
            }

            String pgChildName = safeTable + "_" + partName;
            boolean alreadyExists = existingLower.contains(partName.toLowerCase(Locale.ROOT))
                    || existingLower.contains(pgChildName.toLowerCase(Locale.ROOT));

            Map<String, Object> slot = new LinkedHashMap<>();
            slot.put("partitionName", isPg ? pgChildName : partName);
            slot.put("rangeStart", startDate.format(FMT_ISO_DATE));
            slot.put("rangeEnd", endDate.format(FMT_ISO_DATE));
            slot.put("alreadyExists", alreadyExists);
            plannedPartitions.add(slot);

            if (alreadyExists) {
                skippedExisting.add(isPg ? pgChildName : partName);
                continue;
            }

            if (isPg) {
                createDdls.add("CREATE TABLE IF NOT EXISTS \"" + safeDb + "\".\"" + pgChildName + "\" PARTITION OF \""
                        + safeDb + "\".\"" + safeTable + "\" FOR VALUES FROM ('" + startDate.format(FMT_ISO_DATE)
                        + "') TO ('" + endDate.format(FMT_ISO_DATE) + "');");
            } else if (hasPmax) {
                String safePmax = validateIdentifier(pmaxExactName, "兜底分区名");
                createDdls.add("ALTER TABLE `" + safeDb + "`.`" + safeTable + "` REORGANIZE PARTITION `" + safePmax
                        + "` INTO (PARTITION `" + partName + "` VALUES LESS THAN ('" + endDate.format(FMT_ISO_DATE)
                        + "'), PARTITION `" + safePmax + "` VALUES LESS THAN (MAXVALUE));");
            } else {
                createDdls.add("ALTER TABLE `" + safeDb + "`.`" + safeTable + "` ADD PARTITION (PARTITION `"
                        + partName + "` VALUES LESS THAN ('" + endDate.format(FMT_ISO_DATE) + "'));");
            }
        }

        // 计算过期分区卸载 DDL（默认保留，仅 dropExpired = true 时生成安全卸载语句）
        List<String> expiredPartitions = new ArrayList<>();
        List<String> dropDdls = new ArrayList<>();
        LocalDate cutoffDate = switch (gran) {
            case "DAILY" -> ref.minusDays(ret);
            case "QUARTERLY" -> {
                int qMonth = ((ref.getMonthValue() - 1) / 3) * 3 + 1;
                yield LocalDate.of(ref.getYear(), qMonth, 1).minusMonths(ret * 3L);
            }
            default -> YearMonth.from(ref).minusMonths(ret).atDay(1);
        };

        if (existingPartitions != null) {
            for (String ep : existingPartitions) {
                if (ep == null || ep.isBlank() || !SAFE_IDENTIFIER.matcher(ep.trim()).matches()) continue;
                String cleanEp = ep.trim();
                LocalDate parsedStart = parsePartitionStartDate(cleanEp, safeTable, gran);
                if (parsedStart != null && parsedStart.isBefore(cutoffDate)) {
                    expiredPartitions.add(cleanEp);
                    if (dropExpired) {
                        if (isPg) {
                            dropDdls.add("ALTER TABLE \"" + safeDb + "\".\"" + safeTable + "\" DETACH PARTITION \"" + safeDb + "\".\"" + cleanEp + "\";");
                        } else {
                            dropDdls.add("ALTER TABLE `" + safeDb + "`.`" + safeTable + "` DROP PARTITION `" + cleanEp + "`;");
                        }
                    }
                }
            }
        }

        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("dialect", isPg ? "postgresql" : "mysql");
        plan.put("dbName", safeDb);
        plan.put("tableName", safeTable);
        plan.put("granularity", gran);
        plan.put("cutoffDate", cutoffDate.format(FMT_ISO_DATE));
        plan.put("plannedPartitions", plannedPartitions);
        plan.put("plannedCreateDdls", createDdls);
        plan.put("expiredPartitions", expiredPartitions);
        plan.put("plannedDropDdls", dropDdls);
        plan.put("skippedExistingPartitions", skippedExisting);
        return plan;
    }

    private static LocalDate parsePartitionStartDate(String partName, String tableName, String gran) {
        String s = partName.toLowerCase(Locale.ROOT);
        String tblPrefix = tableName.toLowerCase(Locale.ROOT) + "_";
        if (s.startsWith(tblPrefix)) {
            s = s.substring(tblPrefix.length());
        }
        if ("DAILY".equals(gran)) {
            Matcher m = Pattern.compile("^p(\\d{4})(\\d{2})(\\d{2})$").matcher(s);
            if (m.matches()) {
                return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            }
        } else if ("QUARTERLY".equals(gran)) {
            Matcher m = Pattern.compile("^p(\\d{4})q([1-4])$").matcher(s);
            if (m.matches()) {
                int month = (Integer.parseInt(m.group(2)) - 1) * 3 + 1;
                return LocalDate.of(Integer.parseInt(m.group(1)), month, 1);
            }
        } else {
            Matcher m = Pattern.compile("^p(\\d{4})(\\d{2})$").matcher(s);
            if (m.matches()) {
                return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), 1);
            }
        }
        return null;
    }

    private List<String> queryExistingPartitions(Connection conn, String dbType, String dbName, String tableName) {
        List<String> list = new ArrayList<>();
        boolean isPg = "postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType);
        String sql = isPg
                ? "SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid " +
                "JOIN pg_class p ON p.oid = i.inhparent JOIN pg_namespace n ON n.oid = p.relnamespace " +
                "WHERE n.nspname IN (?, 'public') AND p.relname = ?"
                : "SELECT PARTITION_NAME FROM information_schema.PARTITIONS " +
                "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND PARTITION_NAME IS NOT NULL";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            ps.setString(1, dbName);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (name != null && !name.isBlank()) list.add(name.trim());
                }
            }
        } catch (Exception e) {
            log.debug("查询表 {}.{} 既有分区跳过: {}", dbName, tableName, e.getMessage());
        }
        return list;
    }

    private static String normalizeGranularity(String raw) {
        if (raw == null || raw.isBlank()) return "MONTHLY";
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "DAILY", "MONTHLY", "QUARTERLY" -> up;
            default -> throw new BusinessException("A0400", "不支持的分区粒度：" + raw + "（仅支持 DAILY / MONTHLY / QUARTERLY）");
        };
    }

    private static int toIntFlag(Object raw, int defaultVal) {
        if (raw == null) return defaultVal;
        if (raw instanceof Boolean b) return b ? 1 : 0;
        if (raw instanceof Number n) return n.intValue() != 0 ? 1 : 0;
        String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) return 1;
        if ("false".equals(s) || "0".equals(s) || "no".equals(s)) return 0;
        return defaultVal;
    }

    // =========================================================================
    // Flagship #5 — 数据质量剖析与 Top-10 直方图
    // =========================================================================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DataProfileRequest {
        private Long instanceId;
        private String dbName;
        private String tableName;
        private String sql;
        private Integer sampleLimit;
    }

    public Map<String, Object> profileData(SysUser user, DataProfileRequest req) {
        long startMs = System.currentTimeMillis();
        if (req == null || req.getInstanceId() == null) {
            throw new BusinessException("A0400", "目标实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(req.getInstanceId(), user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String dbName = validateOptionalIdentifier(req.getDbName(), "数据库名");
        if (dbName.isEmpty() && instance.getDatabaseName() != null) {
            dbName = validateOptionalIdentifier(instance.getDatabaseName(), "数据库名");
        }
        int sampleLimit = req.getSampleLimit() != null
                ? Math.max(10, Math.min(req.getSampleLimit(), MAX_PROFILE_SAMPLE_LIMIT))
                : DEFAULT_PROFILE_SAMPLE_LIMIT;

        String targetSql;
        String label;
        if (req.getSql() != null && !req.getSql().isBlank()) {
            SqlQueryService.validateReadOnlySql(req.getSql(), false, dbType);
            targetSql = SqlQueryService.stripLeadingComments(req.getSql());
            label = "只读查询采样";
        } else {
            String tbl = validateIdentifier(req.getTableName(), "表名");
            targetSql = "SELECT * FROM " + qualifyTable(dbName, tbl, toSqlDialect(dbType));
            label = dbName.isEmpty() ? tbl : (dbName + "." + tbl);
        }

        PulledSourceData pulled = pullBoundedMaskedSource(user, instance, dbName, dbType, targetSql, sampleLimit);
        Map<String, Object> profile = computeDataProfile(pulled.columns, pulled.rows, label);
        profile.put("instanceId", instance.getId());
        profile.put("instanceName", instance.getName());
        profile.put("dbName", dbName);
        profile.put("maskedColumns", pulled.maskedColumns);
        profile.put("durationMs", System.currentTimeMillis() - startMs);
        return profile;
    }

    /**
     * 纯函数计算各列空值率、唯一率、极值、均值/分位数与 Top-10 频次直方图
     */
    public static Map<String, Object> computeDataProfile(List<String> columns,
                                                         List<Map<String, Object>> rows,
                                                         String sourceLabel) {
        List<String> cols = columns != null ? columns : Collections.emptyList();
        List<Map<String, Object>> data = rows != null ? rows : Collections.emptyList();
        int totalRows = data.size();

        List<Map<String, Object>> colProfiles = new ArrayList<>(cols.size());
        for (String col : cols) {
            int nullCount = 0;
            Map<String, Integer> freq = new LinkedHashMap<>();
            List<BigDecimal> numericValues = new ArrayList<>();
            List<String> stringValues = new ArrayList<>();
            int minLen = Integer.MAX_VALUE;
            int maxLen = 0;
            long totalLen = 0L;

            for (Map<String, Object> row : data) {
                Object v = row != null ? row.get(col) : null;
                if (v == null || "NULL".equals(String.valueOf(v))) {
                    nullCount++;
                    continue;
                }
                String str = String.valueOf(v);
                freq.merge(str, 1, Integer::sum);
                stringValues.add(str);
                int len = str.length();
                minLen = Math.min(minLen, len);
                maxLen = Math.max(maxLen, len);
                totalLen += len;

                BigDecimal bd = tryToBigDecimal(v);
                if (bd != null) {
                    numericValues.add(bd);
                }
            }

            int nonNullCount = totalRows - nullCount;
            int distinctCount = freq.size();
            double nullPct = totalRows > 0 ? round2((nullCount * 100.0) / totalRows) : 0.0;
            double distinctPct = nonNullCount > 0 ? round2((distinctCount * 100.0) / nonNullCount) : 0.0;

            boolean isNumeric = nonNullCount > 0 && numericValues.size() == nonNullCount;
            String inferredType = nonNullCount == 0 ? "EMPTY" : (isNumeric ? "NUMERIC" : "STRING");

            Object minVal = null;
            Object maxVal = null;
            Object avgVal = null;
            Object p50Val = null;
            Object p95Val = null;

            if (isNumeric && !numericValues.isEmpty()) {
                numericValues.sort(Comparator.naturalOrder());
                minVal = normalizeNumericResult(numericValues.get(0));
                maxVal = normalizeNumericResult(numericValues.get(numericValues.size() - 1));
                BigDecimal sum = BigDecimal.ZERO;
                for (BigDecimal bd : numericValues) sum = sum.add(bd);
                avgVal = normalizeNumericResult(sum.divide(BigDecimal.valueOf(numericValues.size()), 4, RoundingMode.HALF_UP));
                p50Val = normalizeNumericResult(percentile(numericValues, 0.50));
                p95Val = normalizeNumericResult(percentile(numericValues, 0.95));
            } else if (!stringValues.isEmpty()) {
                minVal = Collections.min(stringValues);
                maxVal = Collections.max(stringValues);
            }

            List<Map.Entry<String, Integer>> sortedFreq = new ArrayList<>(freq.entrySet());
            sortedFreq.sort((a, b) -> {
                int c = Integer.compare(b.getValue(), a.getValue());
                return c != 0 ? c : a.getKey().compareTo(b.getKey());
            });
            List<Map<String, Object>> topValues = new ArrayList<>();
            for (int i = 0; i < Math.min(10, sortedFreq.size()); i++) {
                Map.Entry<String, Integer> e = sortedFreq.get(i);
                Map<String, Object> bucket = new LinkedHashMap<>();
                bucket.put("value", e.getKey());
                bucket.put("count", e.getValue());
                bucket.put("pct", nonNullCount > 0 ? round2((e.getValue() * 100.0) / nonNullCount) : 0.0);
                topValues.add(bucket);
            }

            Map<String, Object> cp = new LinkedHashMap<>();
            cp.put("columnName", col);
            cp.put("inferredType", inferredType);
            cp.put("totalCount", totalRows);
            cp.put("nonNullCount", nonNullCount);
            cp.put("nullCount", nullCount);
            cp.put("nullPct", nullPct);
            cp.put("distinctCount", distinctCount);
            cp.put("distinctPct", distinctPct);
            cp.put("min", minVal);
            cp.put("max", maxVal);
            cp.put("avg", avgVal);
            cp.put("p50", p50Val);
            cp.put("p95", p95Val);
            cp.put("minLength", nonNullCount > 0 ? minLen : 0);
            cp.put("maxLength", nonNullCount > 0 ? maxLen : 0);
            cp.put("avgLength", nonNullCount > 0 ? round2((double) totalLen / nonNullCount) : 0.0);
            cp.put("topValues", topValues);
            colProfiles.add(cp);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sourceLabel", sourceLabel != null ? sourceLabel : "");
        out.put("sampledRows", totalRows);
        out.put("columnCount", cols.size());
        out.put("columns", colProfiles);
        return out;
    }

    private static BigDecimal percentile(List<BigDecimal> sorted, double q) {
        if (sorted.isEmpty()) return BigDecimal.ZERO;
        if (sorted.size() == 1) return sorted.get(0);
        int idx = (int) Math.ceil(q * sorted.size()) - 1;
        idx = Math.max(0, Math.min(idx, sorted.size() - 1));
        return sorted.get(idx);
    }

    // =========================================================================
    // Flagship #6 — 锁等待阻塞树与 InnoDB 死锁环路解析
    // =========================================================================

    public record LockWaitEdge(String blockingSessionId, String waitingSessionId, String lockMode, String lockedObject) {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SessionNodeInfo {
        private String sessionId;
        private String user;
        private String host;
        private String db;
        private String command;
        private String state;
        private Long waitSeconds;
        private String sqlText;
    }

    public Map<String, Object> analyzeBlockingTree(SysUser user, Long instanceId, boolean includeDeadlock) {
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String password = dbInstanceService.resolvePassword(instance);

        List<LockWaitEdge> edges = new ArrayList<>();
        Map<String, SessionNodeInfo> sessionMap = new LinkedHashMap<>();
        List<Map<String, Object>> deadlocks = new ArrayList<>();
        String probeStatus = "LIVE_PROBED";
        String probeMessage = "已实时采集活跃锁等待与会话阻塞拓扑";

        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            if ("mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) {
                collectMysqlLocksAndDeadlock(conn, edges, sessionMap, deadlocks, includeDeadlock);
            } else if ("postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
                collectPostgresLocks(conn, edges, sessionMap);
            } else if ("oracle".equals(dbType) || "dameng".equals(dbType)) {
                collectOracleLocks(conn, edges, sessionMap);
            } else {
                probeStatus = "UNSUPPORTED_ENGINE";
                probeMessage = "当前数据库类型暂不支持锁阻塞树采集";
            }
        } catch (Exception ex) {
            log.warn("采集实例 {} 锁等待阻塞树降级: {}", instance.getName(), ex.getMessage());
            probeStatus = "DEGRADED";
            probeMessage = "目标实例当前不可达或缺少锁视图查询权限，已优雅返回空拓扑";
        }

        Map<String, Object> tree = buildBlockingTree(edges, sessionMap);
        tree.put("instanceId", instance.getId());
        tree.put("instanceName", instance.getName());
        tree.put("dbType", dbType);
        tree.put("deadlocks", deadlocks);
        tree.put("probeStatus", probeStatus);
        tree.put("probeMessage", probeMessage);
        tree.put("probedAt", Instant.now().toString());
        return tree;
    }

    /**
     * 纯函数构建 Root Blocker 阻塞血缘树（含 depth、isRootBlocker、downstreamBlockedCount 与防环路保护）
     */
    public static Map<String, Object> buildBlockingTree(List<LockWaitEdge> edges,
                                                        Map<String, SessionNodeInfo> sessionMap) {
        Map<String, SessionNodeInfo> sessions = sessionMap != null ? sessionMap : Collections.emptyMap();
        List<LockWaitEdge> safeEdges = edges != null ? edges : Collections.emptyList();

        Map<String, List<LockWaitEdge>> childrenByParent = new LinkedHashMap<>();
        Set<String> allWaiting = new LinkedHashSet<>();
        Set<String> allBlocking = new LinkedHashSet<>();

        for (LockWaitEdge e : safeEdges) {
            if (e == null || e.blockingSessionId() == null || e.waitingSessionId() == null) continue;
            if (e.blockingSessionId().equals(e.waitingSessionId())) continue;
            childrenByParent.computeIfAbsent(e.blockingSessionId(), k -> new ArrayList<>()).add(e);
            allBlocking.add(e.blockingSessionId());
            allWaiting.add(e.waitingSessionId());
        }

        // Root Blocker = 持锁阻塞他人但自身未被他人阻塞的源头会话
        List<String> rootIds = new ArrayList<>();
        for (String b : allBlocking) {
            if (!allWaiting.contains(b)) {
                rootIds.add(b);
            }
        }
        // 若存在纯闭环互锁（所有节点都被阻塞），取第一个节点作为展示入口防止遗漏
        if (rootIds.isEmpty() && !allBlocking.isEmpty()) {
            rootIds.add(allBlocking.iterator().next());
        }

        List<Map<String, Object>> roots = new ArrayList<>();
        List<Map<String, Object>> flatNodes = new ArrayList<>();
        for (String rootId : rootIds) {
            Set<String> visitedPath = new HashSet<>();
            Map<String, Object> rootNode = buildBlockingNode(rootId, null, null, null, 0, true, childrenByParent, sessions, visitedPath, flatNodes);
            roots.add(rootNode);
        }

        roots.sort((a, b) -> Integer.compare(
                ((Number) b.getOrDefault("downstreamBlockedCount", 0)).intValue(),
                ((Number) a.getOrDefault("downstreamBlockedCount", 0)).intValue()));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("rootBlockerCount", roots.size());
        res.put("totalBlockedSessions", allWaiting.size());
        res.put("roots", roots);
        res.put("flatNodes", flatNodes);
        return res;
    }

    private static Map<String, Object> buildBlockingNode(String sessionId,
                                                         String parentSessionId,
                                                         String lockMode,
                                                         String lockedObject,
                                                         int depth,
                                                         boolean isRoot,
                                                         Map<String, List<LockWaitEdge>> childrenByParent,
                                                         Map<String, SessionNodeInfo> sessions,
                                                         Set<String> visitedPath,
                                                         List<Map<String, Object>> flatNodes) {
        SessionNodeInfo info = sessions.getOrDefault(sessionId, SessionNodeInfo.builder().sessionId(sessionId).build());
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("sessionId", sessionId);
        node.put("blockingSessionId", parentSessionId);
        node.put("depth", depth);
        node.put("isRootBlocker", isRoot);
        node.put("user", safeString(info.getUser()));
        node.put("host", safeString(info.getHost()));
        node.put("db", safeString(info.getDb()));
        node.put("command", safeString(info.getCommand()));
        node.put("state", safeString(info.getState()));
        node.put("waitSeconds", info.getWaitSeconds() != null ? info.getWaitSeconds() : 0L);
        node.put("sqlText", safeString(info.getSqlText()));
        node.put("lockMode", safeString(lockMode));
        node.put("lockedObject", safeString(lockedObject));

        List<Map<String, Object>> children = new ArrayList<>();
        Set<String> uniqueDownstream = new HashSet<>();
        visitedPath.add(sessionId);

        int flatIdx = flatNodes.size();
        flatNodes.add(node);

        List<LockWaitEdge> outgoing = childrenByParent.getOrDefault(sessionId, Collections.emptyList());
        for (LockWaitEdge edge : outgoing) {
            String childId = edge.waitingSessionId();
            if (visitedPath.contains(childId)) {
                continue;
            }
            uniqueDownstream.add(childId);
            Map<String, Object> childNode = buildBlockingNode(
                    childId, sessionId, edge.lockMode(), edge.lockedObject(),
                    depth + 1, false, childrenByParent, sessions, new HashSet<>(visitedPath), flatNodes);
            children.add(childNode);
            Object grand = childNode.get("downstreamBlockedCount");
            if (grand instanceof Number n) {
                // 避免重复计数：以子树节点数累加（无共享父节点时严格精确）
                for (int i = 0; i < n.intValue(); i++) {
                    uniqueDownstream.add(childId + "#" + i);
                }
            }
        }

        node.put("directBlockedCount", children.size());
        node.put("downstreamBlockedCount", uniqueDownstream.size());
        node.put("children", children);
        flatNodes.set(flatIdx, node);
        return node;
    }

    /**
     * 纯函数解析 MySQL SHOW ENGINE INNODB STATUS 中的 LATEST DETECTED DEADLOCK 死锁环路
     */
    public static List<Map<String, Object>> parseInnoDbDeadlockSection(String innodbStatusText) {
        if (innodbStatusText == null || innodbStatusText.isBlank()) {
            return Collections.emptyList();
        }
        int start = innodbStatusText.indexOf("LATEST DETECTED DEADLOCK");
        if (start < 0) {
            return Collections.emptyList();
        }
        String sub = innodbStatusText.substring(start);
        // 截断至下一个主章节分隔线
        Matcher nextSection = Pattern.compile("(?m)^-{10,}\\r?\\n[A-Z][A-Z /()]+\\r?\\n-{10,}").matcher(sub);
        if (nextSection.find(40)) {
            sub = sub.substring(0, nextSection.start());
        }

        String detectedAt = "";
        Matcher tsM = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2})").matcher(sub);
        if (tsM.find()) {
            detectedAt = tsM.group(1);
        }

        String rolledBackTxn = "";
        Matcher rbM = Pattern.compile("\\*\\*\\*\\s+WE ROLL BACK TRANSACTION\\s+\\((\\d+)\\)").matcher(sub);
        if (rbM.find()) {
            rolledBackTxn = rbM.group(1);
        }

        Pattern txnStartPattern = Pattern.compile("\\*\\*\\*\\s+\\((\\d+)\\)\\s+TRANSACTION:");
        Matcher txnMatcher = txnStartPattern.matcher(sub);
        List<Integer> starts = new ArrayList<>();
        List<String> txnLabels = new ArrayList<>();
        while (txnMatcher.find()) {
            starts.add(txnMatcher.start());
            txnLabels.add(txnMatcher.group(1));
        }
        if (starts.isEmpty()) {
            return Collections.emptyList();
        }

        List<Map<String, Object>> transactions = new ArrayList<>();
        for (int i = 0; i < starts.size(); i++) {
            int sIdx = starts.get(i);
            int eIdx = (i + 1 < starts.size()) ? starts.get(i + 1) : sub.length();
            String block = sub.substring(sIdx, eIdx);
            String label = txnLabels.get(i);

            String txnId = extractFirstGroup(block, "TRANSACTION\\s+(\\d+),");
            String activeSec = extractFirstGroup(block, "ACTIVE\\s+(\\d+)\\s+sec");
            String threadId = extractFirstGroup(block, "MySQL thread id\\s+(\\d+)");
            String userHost = extractFirstGroup(block, "localhost\\s+[\\d.]+\\s+(\\S+)");
            if (userHost.isEmpty()) {
                userHost = extractFirstGroup(block, "OS thread handle [^\\n]+?\\s+([A-Za-z0-9_.-]+)\\s*$");
            }

            String sqlText = extractDeadlockSql(block);
            String waitingLock = extractDeadlockLockDetail(block, "WAITING FOR THIS LOCK TO BE GRANTED:");
            String heldLock = extractDeadlockLockDetail(block, "HOLDS THE LOCK\\(S\\):");
            String tableLocked = extractFirstGroup(waitingLock.isEmpty() ? block : waitingLock, "of table\\s+`?([^`\\s,]+`?\\.`?[^`\\s,]+)`?");

            Map<String, Object> t = new LinkedHashMap<>();
            t.put("index", label);
            t.put("transactionId", txnId);
            t.put("threadId", threadId);
            t.put("activeSeconds", activeSec.isEmpty() ? 0 : Integer.parseInt(activeSec));
            t.put("user", userHost);
            t.put("sqlText", sqlText);
            t.put("lockedTable", tableLocked.replace("`", ""));
            t.put("waitingLock", waitingLock);
            t.put("heldLock", heldLock);
            t.put("rolledBackVictim", label.equals(rolledBackTxn));
            transactions.add(t);
        }

        List<Map<String, String>> cycleEdges = new ArrayList<>();
        for (int i = 0; i < transactions.size(); i++) {
            Map<String, Object> curr = transactions.get(i);
            Map<String, Object> next = transactions.get((i + 1) % transactions.size());
            Map<String, String> ce = new LinkedHashMap<>();
            ce.put("fromTxn", "TXN(" + curr.get("index") + ")");
            ce.put("toTxn", "TXN(" + next.get("index") + ")");
            ce.put("lockDetail", String.valueOf(curr.getOrDefault("waitingLock", "")));
            cycleEdges.add(ce);
        }

        Map<String, Object> deadlock = new LinkedHashMap<>();
        deadlock.put("detectedAt", detectedAt);
        deadlock.put("rolledBackTransactionIndex", rolledBackTxn);
        deadlock.put("transactions", transactions);
        deadlock.put("cycleEdges", cycleEdges);
        deadlock.put("suggestion", "建议统一多表/多行更新时的主键加锁顺序，缩短事务持续时间，并核查是否因二级索引间隙锁扩大引发并发死锁。");
        return List.of(deadlock);
    }

    private static String extractDeadlockSql(String block) {
        int waitIdx = block.indexOf("*** (");
        int secondMarker = block.indexOf("*** (", waitIdx + 5);
        String headerPart = secondMarker > 0 ? block.substring(0, secondMarker) : block;
        String[] lines = headerPart.split("\\r?\\n");
        StringBuilder sql = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("***") || t.startsWith("TRANSACTION ")
                    || t.startsWith("mysql tables in use") || t.startsWith("LOCK WAIT")
                    || t.startsWith("MySQL thread id") || t.startsWith("Trx read view")) {
                continue;
            }
            if (sql.length() > 0) sql.append(' ');
            sql.append(t);
        }
        return sql.toString().trim();
    }

    private static String extractDeadlockLockDetail(String block, String marker) {
        int idx = block.indexOf(marker);
        if (idx < 0) return "";
        String tail = block.substring(idx + marker.length());
        int nextStar = tail.indexOf("***");
        if (nextStar > 0) tail = tail.substring(0, nextStar);
        String[] lines = tail.split("\\r?\\n");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("RECORD LOCKS") || t.startsWith("TABLE LOCK")) {
                if (sb.length() > 0) sb.append(" ; ");
                sb.append(t);
            }
        }
        return sb.toString().trim();
    }

    private static String extractFirstGroup(String text, String regex) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = Pattern.compile(regex, Pattern.MULTILINE).matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    private void collectMysqlLocksAndDeadlock(Connection conn,
                                              List<LockWaitEdge> edges,
                                              Map<String, SessionNodeInfo> sessionMap,
                                              List<Map<String, Object>> deadlocks,
                                              boolean includeDeadlock) {
        // 1. 采集活跃会话列表
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = stmt.executeQuery("SHOW FULL PROCESSLIST")) {
                while (rs.next()) {
                    String sid = String.valueOf(rs.getLong("Id"));
                    sessionMap.put(sid, SessionNodeInfo.builder()
                            .sessionId(sid)
                            .user(safeString(rs.getString("User")))
                            .host(safeString(rs.getString("Host")))
                            .db(safeString(rs.getString("db")))
                            .command(safeString(rs.getString("Command")))
                            .state(safeString(rs.getString("State")))
                            .waitSeconds(rs.getLong("Time"))
                            .sqlText(safeString(rs.getString("Info")))
                            .build());
                }
            }
        } catch (Exception e) {
            log.debug("采集 MySQL PROCESSLIST 跳过: {}", e.getMessage());
        }

        // 2. 采集锁等待边（MySQL 8 performance_schema.data_lock_waits -> 兜底 sys.innodb_lock_waits）
        String mysql8Sql = "SELECT b.trx_mysql_thread_id AS blocking_pid, w.trx_mysql_thread_id AS waiting_pid, " +
                "dl.LOCK_MODE, CONCAT(dl.OBJECT_SCHEMA, '.', dl.OBJECT_NAME) AS locked_obj " +
                "FROM performance_schema.data_lock_waits dlw " +
                "JOIN information_schema.INNODB_TRX b ON dlw.BLOCKING_ENGINE_TRANSACTION_ID = b.trx_id " +
                "JOIN information_schema.INNODB_TRX w ON dlw.REQUESTING_ENGINE_TRANSACTION_ID = w.trx_id " +
                "LEFT JOIN performance_schema.data_locks dl ON dlw.REQUESTING_ENGINE_LOCK_ID = dl.ENGINE_LOCK_ID " +
                "LIMIT 200";
        boolean lockQueried = false;
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = stmt.executeQuery(mysql8Sql)) {
                while (rs.next()) {
                    edges.add(new LockWaitEdge(
                            String.valueOf(rs.getLong(1)),
                            String.valueOf(rs.getLong(2)),
                            safeString(rs.getString(3)),
                            safeString(rs.getString(4))));
                }
                lockQueried = true;
            }
        } catch (Exception ignored) {
        }

        if (!lockQueried) {
            String fallbackSql = "SELECT blocking_pid, waiting_pid, locked_type, locked_table FROM sys.innodb_lock_waits LIMIT 200";
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                try (ResultSet rs = stmt.executeQuery(fallbackSql)) {
                    while (rs.next()) {
                        edges.add(new LockWaitEdge(
                                String.valueOf(rs.getLong(1)),
                                String.valueOf(rs.getLong(2)),
                                safeString(rs.getString(3)),
                                safeString(rs.getString(4))));
                    }
                }
            } catch (Exception ignored) {
            }
        }

        // 3. 解析最近一次 InnoDB 死锁环路
        if (includeDeadlock) {
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                try (ResultSet rs = stmt.executeQuery("SHOW ENGINE INNODB STATUS")) {
                    if (rs.next()) {
                        String statusText = rs.getString("Status");
                        deadlocks.addAll(parseInnoDbDeadlockSection(statusText));
                    }
                }
            } catch (Exception e) {
                log.debug("采集 InnoDB 死锁状态跳过: {}", e.getMessage());
            }
        }
    }

    private void collectPostgresLocks(Connection conn, List<LockWaitEdge> edges, Map<String, SessionNodeInfo> sessionMap) {
        String sql = "SELECT a.pid, a.usename, COALESCE(a.client_addr::text, 'local') AS host, a.datname, a.state, " +
                "COALESCE(EXTRACT(EPOCH FROM (now() - a.query_start))::bigint, 0) AS wait_sec, a.query, " +
                "unnest(pg_blocking_pids(a.pid)) AS blocking_pid, COALESCE(a.wait_event, 'Lock') AS lock_mode " +
                "FROM pg_stat_activity a WHERE cardinality(pg_blocking_pids(a.pid)) > 0 LIMIT 200";
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    String waitingPid = String.valueOf(rs.getLong("pid"));
                    String blockingPid = String.valueOf(rs.getLong("blocking_pid"));
                    sessionMap.put(waitingPid, SessionNodeInfo.builder()
                            .sessionId(waitingPid)
                            .user(safeString(rs.getString("usename")))
                            .host(safeString(rs.getString("host")))
                            .db(safeString(rs.getString("datname")))
                            .state(safeString(rs.getString("state")))
                            .waitSeconds(rs.getLong("wait_sec"))
                            .sqlText(safeString(rs.getString("query")))
                            .build());
                    edges.add(new LockWaitEdge(blockingPid, waitingPid, safeString(rs.getString("lock_mode")), safeString(rs.getString("datname"))));
                }
            }
            // 补充源头持锁会话详情
            try (ResultSet rs = stmt.executeQuery(
                    "SELECT pid, usename, COALESCE(client_addr::text, 'local') AS host, datname, state, " +
                            "COALESCE(EXTRACT(EPOCH FROM (now() - query_start))::bigint, 0) AS wait_sec, query " +
                            "FROM pg_stat_activity LIMIT 200")) {
                while (rs.next()) {
                    String pid = String.valueOf(rs.getLong("pid"));
                    sessionMap.putIfAbsent(pid, SessionNodeInfo.builder()
                            .sessionId(pid)
                            .user(safeString(rs.getString("usename")))
                            .host(safeString(rs.getString("host")))
                            .db(safeString(rs.getString("datname")))
                            .state(safeString(rs.getString("state")))
                            .waitSeconds(rs.getLong("wait_sec"))
                            .sqlText(safeString(rs.getString("query")))
                            .build());
                }
            }
        } catch (Exception e) {
            log.debug("采集 PG 锁等待跳过: {}", e.getMessage());
        }
    }

    private void collectOracleLocks(Connection conn, List<LockWaitEdge> edges, Map<String, SessionNodeInfo> sessionMap) {
        String sql = "SELECT sid, blocking_session, username, machine, status, seconds_in_wait, event " +
                "FROM v$session WHERE blocking_session IS NOT NULL";
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    String waitingSid = String.valueOf(rs.getLong("sid"));
                    String blockingSid = String.valueOf(rs.getLong("blocking_session"));
                    sessionMap.put(waitingSid, SessionNodeInfo.builder()
                            .sessionId(waitingSid)
                            .user(safeString(rs.getString("username")))
                            .host(safeString(rs.getString("machine")))
                            .state(safeString(rs.getString("status")))
                            .waitSeconds(rs.getLong("seconds_in_wait"))
                            .build());
                    edges.add(new LockWaitEdge(blockingSid, waitingSid, safeString(rs.getString("event")), ""));
                }
            }
        } catch (Exception e) {
            log.debug("采集 Oracle/达梦锁等待跳过: {}", e.getMessage());
        }
    }

    // =========================================================================
    // Flagship #7 — 异构数据库迁移兼容性评估与目标方言自动改写
    // =========================================================================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MigrationAssessRequest {
        private String sourceDialect;
        private String targetDialect;
        private String sqlBatch;
        private String sqlOrDdlBatch;
        private Long instanceId;
        private String dbName;
    }

    public Map<String, Object> assessMigration(SysUser user, MigrationAssessRequest req) {
        if (req == null) {
            throw new BusinessException("A0400", "迁移兼容性评估参数不能为空");
        }
        String src = normalizeMigrationDialect(req.getSourceDialect(), "mysql");
        String tgt = normalizeMigrationDialect(req.getTargetDialect(), "postgresql");
        String sqlText = (req.getSqlBatch() != null && !req.getSqlBatch().isBlank())
                ? req.getSqlBatch()
                : req.getSqlOrDdlBatch();

        String sourceMode = "DIRECT_SQL";
        if ((sqlText == null || sqlText.isBlank()) && req.getInstanceId() != null) {
            DbInstance instance = dbInstanceService.requireInstanceAccess(req.getInstanceId(), user);
            if (req.getSourceDialect() == null || req.getSourceDialect().isBlank()) {
                src = normalizeMigrationDialect(instance.getDbType(), "mysql");
            }
            String dbName = validateOptionalIdentifier(req.getDbName(), "数据库名");
            if (dbName.isEmpty()) dbName = validateOptionalIdentifier(instance.getDatabaseName(), "数据库名");
            sqlText = sampleInstanceDdls(instance, dbName, 30);
            sourceMode = "SAMPLED_INSTANCE_DDL";
        }
        if (sqlText == null || sqlText.isBlank()) {
            throw new BusinessException("A0400", "请输入待评估的源库 DDL/SQL 脚本，或指定可抽样的源数据库实例");
        }

        Map<String, Object> report = assessMigrationCompatibility(src, tgt, sqlText);
        report.put("sourceMode", sourceMode);
        return report;
    }

    /**
     * 纯函数异构方言迁移兼容扫描与自动改写（Oracle / MySQL / PostgreSQL / TiDB / OceanBase / Dameng）
     */
    public static Map<String, Object> assessMigrationCompatibility(String sourceDialect,
                                                                   String targetDialect,
                                                                   String sqlBatch) {
        String src = normalizeMigrationDialect(sourceDialect, "oracle");
        String tgt = normalizeMigrationDialect(targetDialect, "mysql");
        String original = sqlBatch != null ? sqlBatch : "";
        String rewritten = original;

        List<Map<String, Object>> issues = new ArrayList<>();
        int autoRewrittenCount = 0;

        boolean srcOracleLike = "oracle".equals(src) || "dameng".equals(src);
        boolean srcMysqlLike = "mysql".equals(src) || "tidb".equals(src) || "oceanbase".equals(src);
        boolean srcPg = "postgresql".equals(src);

        boolean tgtMysqlLike = "mysql".equals(tgt) || "tidb".equals(tgt) || "oceanbase".equals(tgt);
        boolean tgtPg = "postgresql".equals(tgt);
        boolean tgtOracleLike = "oracle".equals(tgt) || "dameng".equals(tgt);

        // 1. Oracle / 达梦 -> MySQL / TiDB / OceanBase / PostgreSQL
        if (srcOracleLike && (tgtMysqlLike || tgtPg)) {
            if (Pattern.compile("(?i)\\bVARCHAR2\\s*\\(").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bN?VARCHAR2\\s*\\(\\s*(\\d+)\\s*(?:CHAR|BYTE)?\\s*\\)", "VARCHAR($1)");
                issues.add(migrationIssue("MIG-ORA-001", "LOW", "DATA_TYPE", "VARCHAR2/NVARCHAR2 类型转换",
                        "目标方言不支持 VARCHAR2", "已自动改写为标准 VARCHAR(n)", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bNUMBER\\s*(?:\\(\\s*\\d+(?:\\s*,\\s*\\d+)?\\s*\\))?").matcher(rewritten).find()) {
                String numTarget = tgtPg ? "NUMERIC" : "DECIMAL";
                rewritten = rewritten.replaceAll("(?i)\\bNUMBER\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)", numTarget + "($1,$2)");
                rewritten = rewritten.replaceAll("(?i)\\bNUMBER\\s*\\(\\s*(\\d+)\\s*\\)", "BIGINT");
                rewritten = rewritten.replaceAll("(?i)\\bNUMBER\\b", tgtPg ? "NUMERIC" : "DECIMAL(38,10)");
                issues.add(migrationIssue("MIG-ORA-002", "LOW", "DATA_TYPE", "NUMBER 数值精度映射",
                        "源脚本使用了 Oracle NUMBER 类型", "已自动改写为目标方言 " + numTarget + " / BIGINT", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bCLOB\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bCLOB\\b", tgtPg ? "TEXT" : "LONGTEXT");
                issues.add(migrationIssue("MIG-ORA-003", "LOW", "DATA_TYPE", "CLOB 大文本类型映射",
                        "源脚本包含 CLOB 列定义", "已自动改写为 " + (tgtPg ? "TEXT" : "LONGTEXT"), true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bNVL\\s*\\(").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bNVL\\s*\\(", "COALESCE(");
                issues.add(migrationIssue("MIG-ORA-004", "LOW", "FUNCTION", "NVL 函数方言改写",
                        "源脚本使用了 NVL(a, b)", "已自动改写为跨库标准 COALESCE(a, b)", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bSYSDATE\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bSYSDATE\\b", tgtPg ? "CURRENT_TIMESTAMP" : "NOW()");
                issues.add(migrationIssue("MIG-ORA-005", "LOW", "FUNCTION", "SYSDATE 系统时间函数改写",
                        "源脚本引用 SYSDATE", "已自动改写为 " + (tgtPg ? "CURRENT_TIMESTAMP" : "NOW()"), true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bDECODE\\s*\\(").matcher(rewritten).find()) {
                String beforeDecode = rewritten;
                rewritten = rewritten.replaceAll(
                        "(?i)\\bDECODE\\s*\\(\\s*([^,()]+?)\\s*,\\s*([^,()]+?)\\s*,\\s*([^,()]+?)\\s*,\\s*([^,()]+?)\\s*\\)",
                        "CASE WHEN $1 = $2 THEN $3 ELSE $4 END");
                boolean didRewrite = !beforeDecode.equals(rewritten);
                issues.add(migrationIssue("MIG-ORA-006", didRewrite ? "MEDIUM" : "HIGH", "FUNCTION", "DECODE 条件分支函数",
                        "目标方言不原生支持 Oracle DECODE(...)",
                        didRewrite ? "已自动将四参 DECODE 改写为标准 CASE WHEN 表达式" : "多分支 DECODE 需人工改写为 CASE WHEN ... END",
                        didRewrite));
                if (didRewrite) autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bROWNUM\\b").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-ORA-007", "HIGH", "PAGINATION", "ROWNUM 分页伪列不兼容",
                        "检测到 ROWNUM 分页语法", "请改写为标准 ORDER BY ... LIMIT N OFFSET M 分页语法", false));
            }
            if (Pattern.compile("(?i)\\bCONNECT\\s+BY\\b").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-ORA-008", "BLOCKING", "SYNTAX", "CONNECT BY 层次递归查询不兼容",
                        "检测到 Oracle 专属 START WITH ... CONNECT BY 语法", "需重构为 ANSI 标准 WITH RECURSIVE 递归公用表表达式", false));
            }
            if (Pattern.compile("\\(\\+\\)").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-ORA-009", "BLOCKING", "SYNTAX", "(+) 旧式外连接语法不兼容",
                        "检测到 Oracle (+) 外连接符号", "请改写为标准 LEFT JOIN / RIGHT JOIN ... ON 语法", false));
            }
            if (tgtPg && Pattern.compile("(?i)\\bFROM\\s+DUAL\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\s+FROM\\s+DUAL\\b", "");
                issues.add(migrationIssue("MIG-ORA-010", "LOW", "SYNTAX", "FROM DUAL 伪表移除",
                        "PostgreSQL 无需 FROM DUAL 伪表", "已自动移除 FROM DUAL", true));
                autoRewrittenCount++;
            }
        }

        // 2. MySQL / TiDB / OceanBase -> PostgreSQL / Oracle / 达梦
        if (srcMysqlLike && (tgtPg || tgtOracleLike)) {
            if (rewritten.contains("`")) {
                rewritten = rewritten.replace("`", "\"");
                issues.add(migrationIssue("MIG-MYS-001", "LOW", "IDENTIFIER", "反引号标识符引用转换",
                        "源脚本使用 MySQL 反引号包裹对象名", "已自动转换为 ANSI 双引号标识符", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bAUTO_INCREMENT\\b").matcher(rewritten).find()) {
                String idClause = "dameng".equals(tgt) ? "IDENTITY(1, 1)" : "GENERATED BY DEFAULT AS IDENTITY";
                rewritten = rewritten.replaceAll("(?i)\\bAUTO_INCREMENT\\b", idClause);
                issues.add(migrationIssue("MIG-MYS-002", "MEDIUM", "DDL", "AUTO_INCREMENT 自增列改写",
                        "目标方言不支持 AUTO_INCREMENT 关键字", "已自动改写为 " + idClause, true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bTINYINT\\s*\\(\\s*1\\s*\\)").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bTINYINT\\s*\\(\\s*1\\s*\\)", tgtPg ? "BOOLEAN" : "NUMBER(1)");
                issues.add(migrationIssue("MIG-MYS-003", "LOW", "DATA_TYPE", "TINYINT(1) 布尔类型映射",
                        "目标方言无 TINYINT(1) 写法", "已自动改写为 " + (tgtPg ? "BOOLEAN" : "NUMBER(1)"), true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bDATETIME\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bDATETIME\\b", "TIMESTAMP");
                issues.add(migrationIssue("MIG-MYS-004", "LOW", "DATA_TYPE", "DATETIME 时间类型映射",
                        "目标方言建议使用 TIMESTAMP", "已自动改写为 TIMESTAMP", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\b(BIGINT|INT|INTEGER)\\s+UNSIGNED\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bBIGINT\\s+UNSIGNED\\b", tgtPg ? "NUMERIC(20,0)" : "NUMBER(20)");
                rewritten = rewritten.replaceAll("(?i)\\b(?:INT|INTEGER)\\s+UNSIGNED\\b", "BIGINT");
                issues.add(migrationIssue("MIG-MYS-005", "MEDIUM", "DATA_TYPE", "无符号整型 UNSIGNED 映射",
                        "目标方言不支持 UNSIGNED 修饰符", "已自动升宽映射为 BIGINT / NUMERIC(20,0)", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bENGINE\\s*=\\s*\\w+").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\s*ENGINE\\s*=\\s*\\w+", "")
                        .replaceAll("(?i)\\s*DEFAULT\\s+CHARSET\\s*=\\s*[A-Za-z0-9_]+", "")
                        .replaceAll("(?i)\\s*COLLATE\\s*=\\s*[A-Za-z0-9_]+", "");
                issues.add(migrationIssue("MIG-MYS-006", "LOW", "DDL", "表尾存储引擎与字符集选项剥离",
                        "目标方言不支持 ENGINE=/DEFAULT CHARSET= 表尾语法", "已自动清理表尾存储选项", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bIFNULL\\s*\\(").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bIFNULL\\s*\\(", tgtPg ? "COALESCE(" : "NVL(");
                issues.add(migrationIssue("MIG-MYS-007", "LOW", "FUNCTION", "IFNULL 空值函数映射",
                        "源脚本使用了 IFNULL", "已自动改写为 " + (tgtPg ? "COALESCE" : "NVL"), true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bON\\s+DUPLICATE\\s+KEY\\s+UPDATE\\b").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-MYS-008", "HIGH", "DML", "ON DUPLICATE KEY UPDATE 冲突更新语法",
                        "目标方言不支持 MySQL ON DUPLICATE KEY UPDATE",
                        tgtPg ? "请改写为 INSERT ... ON CONFLICT (...) DO UPDATE SET ..." : "请改写为 MERGE INTO 语法", false));
            }
            if (Pattern.compile("(?i)\\bGROUP_CONCAT\\s*\\(").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-MYS-009", "HIGH", "FUNCTION", "GROUP_CONCAT 聚合函数不兼容",
                        "目标方言无 GROUP_CONCAT 函数",
                        tgtPg ? "请改写为 STRING_AGG(expr, ',')" : "请改写为 LISTAGG(expr, ',') WITHIN GROUP (ORDER BY ...)", false));
            }
            if (Pattern.compile("(?i)\\bLIMIT\\s+(\\d+)\\s*,\\s*(\\d+)\\b").matcher(rewritten).find()) {
                if (tgtPg) {
                    rewritten = rewritten.replaceAll("(?i)\\bLIMIT\\s+(\\d+)\\s*,\\s*(\\d+)\\b", "LIMIT $2 OFFSET $1");
                    issues.add(migrationIssue("MIG-MYS-010", "LOW", "PAGINATION", "LIMIT offset, count 语法改写",
                            "PostgreSQL 使用 LIMIT count OFFSET offset", "已自动改写为标准 LIMIT ... OFFSET ...", true));
                    autoRewrittenCount++;
                } else {
                    issues.add(migrationIssue("MIG-MYS-010", "HIGH", "PAGINATION", "LIMIT offset, count 分页不兼容",
                            "目标方言不支持 LIMIT offset, count", "请改写为 OFFSET N ROWS FETCH NEXT M ROWS ONLY", false));
                }
            }
        }

        // 3. MySQL -> TiDB / OceanBase 分布式兼容提醒
        if ("mysql".equals(src) && ("tidb".equals(tgt) || "oceanbase".equals(tgt))) {
            if (Pattern.compile("(?i)\\bENGINE\\s*=\\s*MyISAM\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bENGINE\\s*=\\s*MyISAM\\b", "ENGINE=InnoDB");
                issues.add(migrationIssue("MIG-DIST-001", "MEDIUM", "ENGINE", "MyISAM 存储引擎不兼容",
                        "分布式数据库不支持非事务 MyISAM 引擎", "已自动改写为 ENGINE=InnoDB", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bCREATE\\s+(?:TRIGGER|PROCEDURE|FUNCTION)\\b").matcher(rewritten).find() && "tidb".equals(tgt)) {
                issues.add(migrationIssue("MIG-DIST-002", "BLOCKING", "OBJECT", "存储过程与触发器受限",
                        "TiDB 不支持触发器与存储过程对象", "请将触发器或存储过程逻辑下沉至应用服务层实现", false));
            }
            if (Pattern.compile("(?i)\\bFULLTEXT\\s+(?:INDEX|KEY)\\b").matcher(rewritten).find() && "tidb".equals(tgt)) {
                issues.add(migrationIssue("MIG-DIST-003", "HIGH", "INDEX", "全文索引 FULLTEXT 兼容差异",
                        "目标分布式版本对原生 FULLTEXT 索引存在限制", "建议评估外部搜索引擎或向量/倒排扩展方案", false));
            }
        }

        // 4. PostgreSQL -> MySQL / TiDB / OceanBase
        if (srcPg && tgtMysqlLike) {
            if (Pattern.compile("(?i)\\bBIGSERIAL\\b").matcher(rewritten).find()
                    || Pattern.compile("(?i)\\bSERIAL\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bBIGSERIAL\\b", "BIGINT AUTO_INCREMENT")
                        .replaceAll("(?i)\\bSERIAL\\b", "INT AUTO_INCREMENT");
                issues.add(migrationIssue("MIG-PG-001", "LOW", "DDL", "SERIAL / BIGSERIAL 自增序列映射",
                        "目标方言不支持 SERIAL 伪类型", "已自动改写为 INT/BIGINT AUTO_INCREMENT", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bJSONB\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bJSONB\\b", "JSON");
                issues.add(migrationIssue("MIG-PG-002", "LOW", "DATA_TYPE", "JSONB 类型转换",
                        "目标方言使用 JSON 类型", "已自动改写为 JSON", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bRETURNING\\b").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-PG-003", "BLOCKING", "DML", "DML RETURNING 子句不兼容",
                        "MySQL/TiDB 不支持 INSERT/UPDATE ... RETURNING", "需拆分为 DML 写入后通过主键回查", false));
            }
            if (Pattern.compile("(?i)\\bILIKE\\b").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-PG-004", "MEDIUM", "SYNTAX", "ILIKE 忽略大小写匹配语法",
                        "目标方言无 ILIKE 运算符", "请改写为 LOWER(col) LIKE LOWER(...) 或使用不区分大小写排序规则", false));
            }
            if (Pattern.compile("::[A-Za-z_]+").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-PG-005", "MEDIUM", "SYNTAX", ":: 双冒号类型强转语法",
                        "目标方言不支持 PostgreSQL ::type 写法", "请改写为标准 CAST(expr AS type)", false));
            }
        }

        // 计算兼容性评分 0~100
        int score = 100;
        int blockingCount = 0;
        for (Map<String, Object> issue : issues) {
            String sev = String.valueOf(issue.get("severity"));
            boolean rewrittenFlag = Boolean.TRUE.equals(issue.get("autoRewritten"));
            if ("BLOCKING".equals(sev)) {
                blockingCount++;
                score -= 18;
            } else if ("HIGH".equals(sev)) {
                score -= rewrittenFlag ? 4 : 10;
            } else if ("MEDIUM".equals(sev)) {
                score -= rewrittenFlag ? 2 : 6;
            } else {
                score -= rewrittenFlag ? 1 : 3;
            }
        }
        score = Math.max(0, Math.min(100, score));
        String grade = score >= 90 ? "A" : (score >= 75 ? "B" : (score >= 60 ? "C" : "D"));
        String level = score >= 85 ? "HIGH" : (score >= 65 ? "MEDIUM" : "LOW");

        int stmtCount = 0;
        for (String part : original.split(";")) {
            if (!part.trim().isEmpty()) stmtCount++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sourceDialect", src);
        out.put("targetDialect", tgt);
        out.put("score", score);
        out.put("grade", grade);
        out.put("compatibilityLevel", level);
        out.put("statementCount", Math.max(1, stmtCount));
        out.put("issueCount", issues.size());
        out.put("blockingCount", blockingCount);
        out.put("autoRewrittenCount", autoRewrittenCount);
        out.put("issues", issues);
        out.put("originalSql", original);
        out.put("rewrittenSql", rewritten);
        return out;
    }

    private static Map<String, Object> migrationIssue(String code, String severity, String category,
                                                      String title, String detail, String suggestion, boolean autoRewritten) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ruleCode", code);
        m.put("severity", severity);
        m.put("category", category);
        m.put("title", title);
        m.put("detail", detail);
        m.put("suggestion", suggestion);
        m.put("autoRewritten", autoRewritten);
        return m;
    }

    private static String normalizeMigrationDialect(String raw, String defaultVal) {
        if (raw == null || raw.isBlank()) return defaultVal;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "pg", "postgres", "postgresql", "opengauss", "kingbase" -> "postgresql";
            case "oracle" -> "oracle";
            case "dm", "dameng" -> "dameng";
            case "tidb" -> "tidb";
            case "oceanbase", "ob" -> "oceanbase";
            default -> "mysql";
        };
    }

    private String sampleInstanceDdls(DbInstance instance, String dbName, int maxTables) {
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String password = dbInstanceService.resolvePassword(instance);
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), dbName);
        StringBuilder sb = new StringBuilder();
        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            List<String> tables = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE' LIMIT ?")) {
                ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
                ps.setString(1, dbName);
                ps.setInt(2, maxTables);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String t = rs.getString(1);
                        if (t != null && SAFE_IDENTIFIER.matcher(t).matches()) tables.add(t);
                    }
                }
            }
            if ("mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) {
                try (Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                    for (String t : tables) {
                        try (ResultSet rs = stmt.executeQuery("SHOW CREATE TABLE `" + dbName + "`.`" + t + "`")) {
                            if (rs.next()) {
                                sb.append(rs.getString(2)).append(";\n\n");
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        } catch (Exception ex) {
            throw new BusinessException("A0500", "抽样源实例 DDL 失败：" + SqlQueryService.sanitizeDbError(ex));
        }
        return sb.toString();
    }

    // =========================================================================
    // 私有辅助工具
    // =========================================================================

    private Map<Long, String> buildVisibleInstanceNameMap(SysUser user) {
        Map<Long, String> map = new HashMap<>();
        List<DbInstance> list = dbInstanceService.listInstancesForUser(user);
        if (list != null) {
            for (DbInstance inst : list) {
                if (inst != null && inst.getId() != null) {
                    map.put(inst.getId(), inst.getName() != null ? inst.getName() : ("实例 #" + inst.getId()));
                }
            }
        }
        return map;
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }

    private static String safeString(String s) {
        return s == null ? "" : s.trim();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    @FunctionalInterface
    private interface SqlMetaSupplier {
        String get() throws Exception;
    }

    private static String safeMeta(SqlMetaSupplier supplier) {
        try {
            String s = supplier.get();
            return s != null ? s : "";
        } catch (Exception ignored) {
            return "";
        }
    }
}
