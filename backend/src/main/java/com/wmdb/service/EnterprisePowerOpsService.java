package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.SQLOrderingSpecification;
import com.alibaba.druid.sql.ast.SQLOver;
import com.alibaba.druid.sql.ast.SQLSetQuantifier;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.*;
import com.alibaba.druid.sql.ast.statement.*;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.temporal.ChronoUnit;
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
    private static final Pattern SAFE_BINLOG_FILE = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final ObjectMapper SHARED_JSON_MAPPER = new ObjectMapper();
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

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LiveFlashbackExtractRequest {
        private Long instanceId;
        private String dbName;
        private String tableName;
        private String dialect;
        /** MySQL/MariaDB/OceanBase 指定 Binlog 文件名，留空自动探测 SHOW MASTER STATUS */
        private String binlogFile;
        private Long startPosition;
        private Long endPosition;
        private Integer limit;
        /** Oracle/Dameng/TiDB 时间点或时间区间 */
        private String targetTimestamp;
        private String startTimestamp;
        private String endTimestamp;
        private String whereClause;
        /** PostgreSQL 逻辑复制槽名与解码格式（AUTO | WAL2JSON | TEST_DECODING） */
        private String slotName;
        private String decoderFormat;
        private List<String> primaryKeyColumns;
        /** 可选一键生成数据恢复审批工单 */
        private Boolean createTicket;
        private Boolean autoSubmitTicket;
        private String ticketReason;
    }

    public record LiveBinlogEventRow(String logName, long pos, String eventType, long serverId, long endLogPos, String info) {
    }

    public record PgLogicalChangeRecord(String lsn, String xid, String data) {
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
     * 实时直连多方言时间点闪回抽取（无需手工粘贴 mysqlbinlog）：
     * <ul>
     *   <li>MySQL / MariaDB / OceanBase：SHOW MASTER STATUS + SHOW BINARY LOGS + SHOW BINLOG EVENTS + information_schema.COLUMNS 绑定；</li>
     *   <li>Oracle / 达梦：AS OF TIMESTAMP / VERSIONS BETWEEN TIMESTAMP 历史版本逆向重构；</li>
     *   <li>TiDB：AS OF TIMESTAMP 或 SESSION @@tidb_snapshot 历史快照对比；</li>
     *   <li>PostgreSQL / openGauss / Kingbase：pg_logical_slot_peek_changes + wal2json / test_decoding 逆向解析。</li>
     * </ul>
     */
    public Map<String, Object> extractLiveFlashback(SysUser user, LiveFlashbackExtractRequest req) {
        if (req == null || req.getInstanceId() == null) {
            throw new BusinessException("A0400", "实时闪回抽取必须指定目标数据库实例 ID");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(req.getInstanceId(), user);
        String dialect = (req.getDialect() != null && !req.getDialect().isBlank())
                ? req.getDialect().trim().toLowerCase(Locale.ROOT)
                : JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String dbName = validateOptionalIdentifier(req.getDbName(), "数据库名");
        if (dbName.isEmpty() && instance.getDatabaseName() != null) {
            dbName = validateOptionalIdentifier(instance.getDatabaseName(), "数据库名");
        }
        String tableName = validateOptionalIdentifier(req.getTableName(), "表名");
        int limit = req.getLimit() != null ? Math.max(1, Math.min(req.getLimit(), 2000)) : 200;

        Map<String, Object> result = switch (dialect) {
            case "mysql", "mariadb", "oceanbase" -> extractMysqlLiveBinlog(instance, dialect, dbName, tableName, req, limit);
            case "tidb" -> extractTidbLiveFlashback(instance, dbName, tableName, req, limit);
            case "oracle", "dameng", "dm" -> extractOracleDamengLiveFlashback(instance, dialect, dbName, tableName, req, limit);
            case "postgresql", "postgres", "opengauss", "kingbase" -> extractPostgresLogicalFlashback(instance, dialect, dbName, tableName, req, limit);
            default -> throw new BusinessException("A0400", "当前数据库方言暂不支持实时网络闪回抽取：" + dialect);
        };

        result.put("instanceId", instance.getId());
        result.put("instanceName", instance.getName());
        result.put("dialect", dialect);
        result.put("extractedAt", Instant.now().toString());

        // 可选 1-Click 自动生成数据恢复审批工单
        if (Boolean.TRUE.equals(req.getCreateTicket())) {
            String undoScript = result.get("undoScript") != null ? String.valueOf(result.get("undoScript")).trim() : "";
            String dmlOnly = stripSqlComments(undoScript);
            if (!dmlOnly.isEmpty()) {
                int expectedRows = 1;
                if (result.get("diffs") instanceof Collection<?> c && !c.isEmpty()) {
                    expectedRows = c.size();
                }
                Map<String, Object> ticketRes = createFlashbackTicket(user, FlashbackTicketRequest.builder()
                        .instanceId(instance.getId())
                        .dbName(dbName)
                        .undoSql(undoScript)
                        .expectedRows(expectedRows)
                        .autoSubmit(req.getAutoSubmitTicket() == null || req.getAutoSubmitTicket())
                        .reason(req.getTicketReason() != null && !req.getTicketReason().isBlank()
                                ? req.getTicketReason().trim()
                                : "实时闪回抽取一键生成数据恢复工单 (" + dialect + ")")
                        .build());
                result.put("ticket", ticketRes);
            } else {
                result.put("ticket", Map.of("created", false, "message", "本次实时抽取未生成可执行 DML 补偿脚本，未创建工单"));
            }
        }
        return result;
    }

    private Map<String, Object> extractMysqlLiveBinlog(DbInstance instance,
                                                       String dialect,
                                                       String dbName,
                                                       String tableName,
                                                       LiveFlashbackExtractRequest req,
                                                       int limit) {
        String password = dbInstanceService.resolvePassword(instance);
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dialect, instance.getJdbcUrl(), dbName);
        Map<String, Object> masterStatus = new LinkedHashMap<>();
        List<Map<String, Object>> binlogFiles = new ArrayList<>();
        List<LiveBinlogEventRow> rawEvents = new ArrayList<>();
        List<String> boundColumns = new ArrayList<>();
        List<String> pkColumns = req.getPrimaryKeyColumns() != null
                ? req.getPrimaryKeyColumns().stream().filter(s -> s != null && !s.isBlank()).map(c -> validateIdentifier(c, "主键列")).toList()
                : new ArrayList<>();
        String probeStatus = "LIVE_EXTRACTED";
        String probeMessage = "已通过网络实时拉取 Binlog 事件并绑定表结构元数据";

        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            try { conn.setReadOnly(true); } catch (Exception ignored) {}

            // 1. SHOW MASTER STATUS (兼容 MySQL 8.4+ SHOW BINARY LOG STATUS)
            boolean masterQueried = false;
            for (String statusSql : List.of("SHOW MASTER STATUS", "SHOW BINARY LOG STATUS")) {
                try (Statement st = conn.createStatement()) {
                    st.setQueryTimeout(8);
                    try (ResultSet rs = st.executeQuery(statusSql)) {
                        if (rs.next()) {
                            masterStatus.put("file", safeString(rs.getString(1)));
                            masterStatus.put("position", rs.getLong(2));
                            ResultSetMetaData md = rs.getMetaData();
                            if (md.getColumnCount() >= 5) {
                                masterStatus.put("executedGtidSet", safeString(rs.getString(5)));
                            }
                            masterQueried = true;
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            // 2. SHOW BINARY LOGS
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(8);
                try (ResultSet rs = st.executeQuery("SHOW BINARY LOGS")) {
                    while (rs.next()) {
                        Map<String, Object> f = new LinkedHashMap<>();
                        f.put("logName", safeString(rs.getString(1)));
                        f.put("fileSize", rs.getLong(2));
                        binlogFiles.add(f);
                    }
                }
            } catch (Exception ignored) {
            }

            // 3. 确定目标 Binlog 文件与起始位点
            String targetFile = req.getBinlogFile() != null ? req.getBinlogFile().trim() : "";
            if (targetFile.isEmpty() && masterStatus.get("file") != null) {
                targetFile = String.valueOf(masterStatus.get("file"));
            }
            if (targetFile.isEmpty() && !binlogFiles.isEmpty()) {
                targetFile = String.valueOf(binlogFiles.get(binlogFiles.size() - 1).get("logName"));
            }
            if (!targetFile.isEmpty() && !SAFE_BINLOG_FILE.matcher(targetFile).matches()) {
                throw new BusinessException("A0400", "非法的 Binlog 文件名：" + targetFile);
            }

            long startPos = req.getStartPosition() != null && req.getStartPosition() >= 4L ? req.getStartPosition() : 4L;
            Long endPos = req.getEndPosition();

            // 4. SHOW BINLOG EVENTS IN '<file>' FROM <pos> LIMIT <limit>
            if (!targetFile.isEmpty()) {
                String eventsSql = "SHOW BINLOG EVENTS IN '" + targetFile + "' FROM " + startPos + " LIMIT " + limit;
                try (Statement st = conn.createStatement()) {
                    st.setQueryTimeout(PROBE_TIMEOUT_SEC);
                    try (ResultSet rs = st.executeQuery(eventsSql)) {
                        while (rs.next()) {
                            long pos = rs.getLong("Pos");
                            long endLogPos = rs.getLong("End_log_pos");
                            if (endPos != null && endPos > 0 && pos > endPos) {
                                break;
                            }
                            rawEvents.add(new LiveBinlogEventRow(
                                    safeString(rs.getString("Log_name")),
                                    pos,
                                    safeString(rs.getString("Event_type")),
                                    rs.getLong("Server_id"),
                                    endLogPos,
                                    safeString(rs.getString("Info"))));
                        }
                    }
                }
            } else if (!masterQueried) {
                probeStatus = "BINLOG_DISABLED_OR_NO_PRIVILEGE";
                probeMessage = "目标实例未开启 Binlog 或账号缺少 REPLICATION CLIENT / SHOW BINARY LOGS 权限";
            }

            // 5. information_schema.COLUMNS 列序与主键元数据绑定
            if (!dbName.isEmpty() && !tableName.isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COLUMN_NAME, COLUMN_KEY FROM information_schema.COLUMNS "
                                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION")) {
                    ps.setQueryTimeout(8);
                    ps.setString(1, dbName);
                    ps.setString(2, tableName);
                    try (ResultSet rs = ps.executeQuery()) {
                        List<String> probedPks = new ArrayList<>();
                        while (rs.next()) {
                            String col = rs.getString(1);
                            String key = rs.getString(2);
                            if (col != null && SAFE_IDENTIFIER.matcher(col).matches()) {
                                boundColumns.add(col);
                                if ("PRI".equalsIgnoreCase(key)) {
                                    probedPks.add(col);
                                }
                            }
                        }
                        if (pkColumns.isEmpty() && !probedPks.isEmpty()) {
                            pkColumns = probedPks;
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            log.warn("实时拉取 MySQL Binlog 事件失败 ({}): {}", instance.getName(), ex.getMessage());
            probeStatus = "DEGRADED";
            probeMessage = "实时拉取 Binlog 事件降级：" + SqlQueryService.sanitizeDbError(ex);
        }

        Map<String, Object> parsed = parseLiveMysqlBinlogEvents(rawEvents, dbName, tableName, boundColumns, pkColumns, dialect);
        parsed.put("mode", "LIVE_MYSQL_BINLOG");
        parsed.put("masterStatus", masterStatus);
        parsed.put("binlogFiles", binlogFiles);
        parsed.put("tableColumns", boundColumns);
        parsed.put("primaryKeyColumns", pkColumns);
        parsed.put("probeStatus", probeStatus);
        parsed.put("probeMessage", probeMessage);
        return parsed;
    }

    /**
     * 纯函数解析 SHOW BINLOG EVENTS 实时事件流，识别 Table_map、Write/Update/Delete_rows、Query/Xid/Gtid 事务边界并生成 Undo 预览。
     */
    public static Map<String, Object> parseLiveMysqlBinlogEvents(List<LiveBinlogEventRow> events,
                                                                 String filterDb,
                                                                 String filterTable,
                                                                 List<String> boundColumns,
                                                                 List<String> pkCols,
                                                                 String dialectName) {
        SqlDialect dialect = toSqlDialect(dialectName);
        List<LiveBinlogEventRow> safeEvents = events != null ? events : Collections.emptyList();
        List<Map<String, Object>> structuredEvents = new ArrayList<>();
        List<Map<String, Object>> diffs = new ArrayList<>();
        StringBuilder undoScript = new StringBuilder();
        undoScript.append("-- Pacer 实时网络 Binlog 闪回分析与逆向补偿脚本\n");

        String currentGtid = "";
        String activeTableDb = filterDb != null ? filterDb : "";
        String activeTableName = filterTable != null ? filterTable : "";
        int rowEventCount = 0;
        int statementDmlCount = 0;
        int insertUndo = 0, updateUndo = 0, deleteUndo = 0;

        Pattern tableMapPattern = Pattern.compile("table_id:\\s*\\d+\\s+\\(([^.\\s)]+)\\.([^\\s)]+)\\)", Pattern.CASE_INSENSITIVE);
        StringBuilder embeddedRowBlocks = new StringBuilder();

        for (LiveBinlogEventRow ev : safeEvents) {
            if (ev == null) continue;
            String type = ev.eventType() != null ? ev.eventType().trim() : "";
            String info = ev.info() != null ? ev.info().trim() : "";

            if ("Gtid".equalsIgnoreCase(type) || "Anonymous_Gtid".equalsIgnoreCase(type)) {
                currentGtid = info;
            }
            if ("Table_map".equalsIgnoreCase(type)) {
                Matcher tm = tableMapPattern.matcher(info);
                if (tm.find()) {
                    activeTableDb = tm.group(1).replace("`", "").trim();
                    activeTableName = tm.group(2).replace("`", "").trim();
                }
            }

            boolean matchesTarget = true;
            if (filterDb != null && !filterDb.isBlank() && !activeTableDb.isBlank()
                    && !filterDb.equalsIgnoreCase(activeTableDb)) {
                matchesTarget = false;
            }
            if (filterTable != null && !filterTable.isBlank() && !activeTableName.isBlank()
                    && !filterTable.equalsIgnoreCase(activeTableName)) {
                matchesTarget = false;
            }

            boolean isRowEvent = type.startsWith("Write_rows") || type.startsWith("Update_rows") || type.startsWith("Delete_rows");
            boolean isQueryEvent = "Query".equalsIgnoreCase(type);
            if (isRowEvent && matchesTarget) {
                rowEventCount++;
                if (info.contains("### ")) {
                    embeddedRowBlocks.append(info).append('\n');
                }
            }

            // 若为 STATEMENT/MIXED 格式 DML Query 事件（如 INSERT INTO ... / UPDATE ... / DELETE ...）
            if (isQueryEvent && !info.isEmpty()) {
                String cleanInfo = info;
                int semi = info.indexOf(';');
                if (semi > 0 && info.substring(0, semi).trim().toLowerCase(Locale.ROOT).startsWith("use ")) {
                    String useDb = info.substring(4, semi).replace("`", "").trim();
                    if (SAFE_IDENTIFIER.matcher(useDb).matches()) {
                        activeTableDb = useDb;
                    }
                    cleanInfo = info.substring(semi + 1).trim();
                }
                String upper = cleanInfo.toUpperCase(Locale.ROOT);
                if ((upper.startsWith("INSERT ") || upper.startsWith("UPDATE ") || upper.startsWith("DELETE "))
                        && (filterTable == null || filterTable.isBlank()
                        || cleanInfo.toLowerCase(Locale.ROOT).contains(filterTable.toLowerCase(Locale.ROOT)))) {
                    statementDmlCount++;
                    String op = upper.startsWith("INSERT ") ? "INSERT" : (upper.startsWith("UPDATE ") ? "UPDATE" : "DELETE");
                    String noteSql = "-- [pos=" + ev.pos() + ".." + ev.endLogPos() + "] 原语句 (" + op + "): " + cleanInfo;
                    Map<String, Object> diff = buildDiffItem(
                            diffs.size() + 1, op, activeTableDb,
                            activeTableName.isEmpty() ? filterTable : activeTableName,
                            Collections.emptyMap(), Collections.emptyMap(),
                            boundColumns != null ? boundColumns : Collections.emptyList(),
                            noteSql);
                    diff.put("logName", ev.logName());
                    diff.put("pos", ev.pos());
                    diff.put("endLogPos", ev.endLogPos());
                    diff.put("gtid", currentGtid);
                    diffs.add(diff);
                    undoScript.append(noteSql).append('\n');
                }
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("logName", ev.logName());
            item.put("pos", ev.pos());
            item.put("endLogPos", ev.endLogPos());
            item.put("eventType", type);
            item.put("serverId", ev.serverId());
            item.put("gtid", currentGtid);
            item.put("dbName", activeTableDb);
            item.put("tableName", activeTableName);
            item.put("info", info);
            item.put("matchesTarget", matchesTarget);
            structuredEvents.add(item);
        }

        // 若实时事件中包含已解码的 ROW 行片段，直接调用行级逆向解析器生成完整 LIFO Undo SQL
        if (!embeddedRowBlocks.isEmpty()) {
            Map<String, Object> rowParsed = parseRowBinlogToUndo(
                    embeddedRowBlocks.toString(),
                    filterDb != null ? filterDb : activeTableDb,
                    filterTable != null ? filterTable : activeTableName,
                    boundColumns,
                    dialect.name());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rowDiffs = (List<Map<String, Object>>) rowParsed.get("diffs");
            @SuppressWarnings("unchecked")
            Map<String, Object> rowSummary = (Map<String, Object>) rowParsed.get("summary");
            if (rowDiffs != null) {
                diffs = rowDiffs;
            }
            undoScript = new StringBuilder(String.valueOf(rowParsed.get("undoScript")));
            if (rowSummary != null) {
                insertUndo = ((Number) rowSummary.getOrDefault("insertUndoCount", 0)).intValue();
                updateUndo = ((Number) rowSummary.getOrDefault("updateUndoCount", 0)).intValue();
                deleteUndo = ((Number) rowSummary.getOrDefault("deleteUndoCount", 0)).intValue();
            }
        } else if (rowEventCount > 0 && diffs.isEmpty()) {
            undoScript.append("-- 检测到 ").append(rowEventCount)
                    .append(" 条 ROW 格式二进制行事件（已绑定字段：")
                    .append(boundColumns != null && !boundColumns.isEmpty() ? String.join(", ", boundColumns) : "待查询表结构")
                    .append("）。\n");
            for (Map<String, Object> evItem : structuredEvents) {
                String t = String.valueOf(evItem.get("eventType"));
                if (Boolean.TRUE.equals(evItem.get("matchesTarget"))
                        && (t.startsWith("Write_rows") || t.startsWith("Update_rows") || t.startsWith("Delete_rows"))) {
                    String op = t.startsWith("Write_rows") ? "INSERT" : (t.startsWith("Update_rows") ? "UPDATE" : "DELETE");
                    Map<String, Object> d = buildDiffItem(
                            diffs.size() + 1, op,
                            String.valueOf(evItem.get("dbName")),
                            String.valueOf(evItem.get("tableName")),
                            Collections.emptyMap(), Collections.emptyMap(),
                            boundColumns != null ? boundColumns : Collections.emptyList(),
                            "-- ROW 事件位点 " + evItem.get("logName") + ":" + evItem.get("pos") + ".." + evItem.get("endLogPos") + " (" + t + ")");
                    d.put("logName", evItem.get("logName"));
                    d.put("pos", evItem.get("pos"));
                    d.put("endLogPos", evItem.get("endLogPos"));
                    d.put("gtid", evItem.get("gtid"));
                    diffs.add(d);
                }
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalBinlogEvents", structuredEvents.size());
        summary.put("matchedRowEvents", rowEventCount);
        summary.put("statementDmlEvents", statementDmlCount);
        summary.put("totalEvents", diffs.size());
        summary.put("insertUndoCount", insertUndo);
        summary.put("updateUndoCount", updateUndo);
        summary.put("deleteUndoCount", deleteUndo);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("events", structuredEvents);
        res.put("diffs", diffs);
        res.put("undoScript", undoScript.toString());
        res.put("summary", summary);
        return res;
    }

    private Map<String, Object> extractOracleDamengLiveFlashback(DbInstance instance,
                                                                 String dialect,
                                                                 String dbName,
                                                                 String tableName,
                                                                 LiveFlashbackExtractRequest req,
                                                                 int limit) {
        if (tableName == null || tableName.isBlank()) {
            throw new BusinessException("A0400", "Oracle / 达梦实时闪回必须指定目标表名");
        }
        SqlDialect sqlDialect = SqlDialect.ORACLE;
        String qualified = qualifyTable(dbName, tableName, sqlDialect);
        List<String> pkCols = (req.getPrimaryKeyColumns() != null && !req.getPrimaryKeyColumns().isEmpty())
                ? req.getPrimaryKeyColumns().stream().map(c -> validateIdentifier(c, "主键列")).toList()
                : List.of("id");
        String safeWhere = (req.getWhereClause() != null && !req.getWhereClause().isBlank())
                ? " WHERE " + DataArchivingService.validateFilterCondition(req.getWhereClause(), dialect)
                : "";

        boolean useVersions = req.getStartTimestamp() != null && !req.getStartTimestamp().isBlank()
                && req.getEndTimestamp() != null && !req.getEndTimestamp().isBlank();

        String startTs = req.getStartTimestamp() != null ? req.getStartTimestamp().trim().replace('T', ' ') : "";
        String endTs = req.getEndTimestamp() != null ? req.getEndTimestamp().trim().replace('T', ' ') : "";
        String targetTs = req.getTargetTimestamp() != null ? req.getTargetTimestamp().trim().replace('T', ' ') : startTs;

        if (useVersions) {
            if (!SAFE_TIMESTAMP.matcher(startTs).matches() || !SAFE_TIMESTAMP.matcher(endTs).matches()) {
                throw new BusinessException("A0400", "起止闪回时间点格式非法，请使用 yyyy-MM-dd HH:mm:ss 格式");
            }
        } else if (!SAFE_TIMESTAMP.matcher(targetTs).matches()) {
            throw new BusinessException("A0400", "目标闪回时间点格式非法，请使用 yyyy-MM-dd HH:mm:ss 格式");
        }

        String versionsSql = useVersions
                ? "SELECT VERSIONS_STARTTIME, VERSIONS_ENDTIME, VERSIONS_XID, VERSIONS_OPERATION, t.* FROM "
                + qualified + " VERSIONS BETWEEN TIMESTAMP TO_TIMESTAMP('" + startTs + "', 'YYYY-MM-DD HH24:MI:SS') AND TO_TIMESTAMP('"
                + endTs + "', 'YYYY-MM-DD HH24:MI:SS') t" + safeWhere + " FETCH FIRST " + limit + " ROWS ONLY"
                : "";
        String asOfSql = "SELECT * FROM " + qualified + " AS OF TIMESTAMP TO_TIMESTAMP('" + targetTs
                + "', 'YYYY-MM-DD HH24:MI:SS')" + safeWhere + " FETCH FIRST " + limit + " ROWS ONLY";
        String currentSql = "SELECT * FROM " + qualified + safeWhere + " FETCH FIRST " + limit + " ROWS ONLY";

        String password = dbInstanceService.resolvePassword(instance);
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dialect, instance.getJdbcUrl(), dbName);
        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            if (useVersions) {
                try {
                    List<Map<String, Object>> versionRows = queryRowsForFlashback(conn, versionsSql, limit);
                    Map<String, Object> parsed = parseOracleFlashbackVersions(dbName, tableName, versionRows, pkCols);
                    parsed.put("mode", "LIVE_ORACLE_VERSIONS");
                    parsed.put("querySql", versionsSql);
                    parsed.put("probeStatus", "LIVE_EXTRACTED");
                    return parsed;
                } catch (Exception versionsEx) {
                    log.debug("VERSIONS BETWEEN TIMESTAMP 降级为 AS OF TIMESTAMP 对比: {}", versionsEx.getMessage());
                }
            }
            List<Map<String, Object>> pastRows = queryRowsForFlashback(conn, asOfSql, limit);
            List<Map<String, Object>> nowRows = queryRowsForFlashback(conn, currentSql, limit);
            Map<String, Object> diff = diffSnapshotRowsByPk(dbName, tableName, pastRows, nowRows, pkCols, sqlDialect);
            diff.put("mode", "LIVE_ORACLE_AS_OF");
            diff.put("querySql", asOfSql);
            diff.put("targetTimestamp", targetTs);
            diff.put("probeStatus", "LIVE_EXTRACTED");
            return diff;
        } catch (Exception ex) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("mode", useVersions ? "LIVE_ORACLE_VERSIONS" : "LIVE_ORACLE_AS_OF");
            fallback.put("querySql", useVersions ? versionsSql : asOfSql);
            fallback.put("diffs", Collections.emptyList());
            fallback.put("undoScript", "-- Oracle/达梦闪回只读探测语句：\n" + (useVersions ? versionsSql : asOfSql) + ";\n");
            fallback.put("summary", Map.of("totalEvents", 0, "insertUndoCount", 0, "updateUndoCount", 0, "deleteUndoCount", 0));
            fallback.put("probeStatus", "DEGRADED");
            fallback.put("probeMessage", "目标库不可达或超出 UNDO_RETENTION 窗口：" + SqlQueryService.sanitizeDbError(ex));
            return fallback;
        }
    }

    /**
     * 纯函数解析 Oracle / 达梦 {@code VERSIONS BETWEEN TIMESTAMP} 结果集并按 LIFO 倒序生成补偿 Undo SQL。
     */
    public static Map<String, Object> parseOracleFlashbackVersions(String dbName,
                                                                   String tableName,
                                                                   List<Map<String, Object>> versionRows,
                                                                   List<String> pkCols) {
        SqlDialect dialect = SqlDialect.ORACLE;
        String qualified = qualifyTable(dbName, tableName, dialect);
        List<Map<String, Object>> safeRows = versionRows != null ? versionRows : Collections.emptyList();
        List<String> safePks = (pkCols != null && !pkCols.isEmpty())
                ? pkCols.stream().map(c -> validateIdentifier(c, "主键列")).toList()
                : List.of("id");

        List<Map<String, Object>> diffs = new ArrayList<>();
        StringBuilder script = new StringBuilder("-- Pacer Oracle/达梦 VERSIONS BETWEEN TIMESTAMP 闪回补偿脚本\n");
        int ins = 0, upd = 0, del = 0;

        // 按主键跟踪前序镜像以便对 UPDATE (U) 生成精确回退值
        Map<String, Map<String, Object>> prevByPk = new HashMap<>();
        List<Map<String, Object>> chronoEvents = new ArrayList<>();

        for (Map<String, Object> raw : safeRows) {
            if (raw == null) continue;
            String opCode = "";
            String xid = "";
            LinkedHashMap<String, Object> dataCols = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : raw.entrySet()) {
                String k = e.getKey();
                if (k == null) continue;
                String upper = k.toUpperCase(Locale.ROOT);
                if ("VERSIONS_OPERATION".equals(upper)) {
                    opCode = e.getValue() != null ? String.valueOf(e.getValue()).trim().toUpperCase(Locale.ROOT) : "";
                } else if ("VERSIONS_XID".equals(upper)) {
                    xid = e.getValue() != null ? String.valueOf(e.getValue()).trim() : "";
                } else if ("VERSIONS_STARTTIME".equals(upper) || "VERSIONS_ENDTIME".equals(upper)
                        || "VERSIONS_STARTSCN".equals(upper) || "VERSIONS_ENDSCN".equals(upper)) {
                    // 伪列跳过
                } else if (SAFE_IDENTIFIER.matcher(k).matches()) {
                    dataCols.put(k, e.getValue());
                }
            }
            String pkKey = buildPkKey(dataCols, safePks);
            Map<String, Object> prev = prevByPk.get(pkKey);

            if ("I".equals(opCode)) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("op", "INSERT");
                ev.put("xid", xid);
                ev.put("before", Collections.emptyMap());
                ev.put("after", dataCols);
                chronoEvents.add(ev);
                prevByPk.put(pkKey, dataCols);
            } else if ("D".equals(opCode)) {
                Map<String, Object> restored = prev != null ? prev : dataCols;
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("op", "DELETE");
                ev.put("xid", xid);
                ev.put("before", restored);
                ev.put("after", Collections.emptyMap());
                chronoEvents.add(ev);
                prevByPk.remove(pkKey);
            } else if ("U".equals(opCode)) {
                Map<String, Object> before = prev != null ? prev : dataCols;
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("op", "UPDATE");
                ev.put("xid", xid);
                ev.put("before", before);
                ev.put("after", dataCols);
                chronoEvents.add(ev);
                prevByPk.put(pkKey, dataCols);
            } else {
                // 区间起点基线快照行（VERSIONS_OPERATION 为 NULL），作为后续 UPDATE/DELETE 的前镜像
                prevByPk.put(pkKey, dataCols);
            }
        }

        Collections.reverse(chronoEvents);
        for (Map<String, Object> ev : chronoEvents) {
            String op = String.valueOf(ev.get("op"));
            @SuppressWarnings("unchecked")
            Map<String, Object> before = (Map<String, Object>) ev.get("before");
            @SuppressWarnings("unchecked")
            Map<String, Object> after = (Map<String, Object>) ev.get("after");
            String undo;
            List<String> changed = new ArrayList<>();
            if ("DELETE".equals(op)) {
                undo = buildUndoInsertSql(qualified, before, dialect);
                ins++;
                changed.addAll(before.keySet());
            } else if ("INSERT".equals(op)) {
                undo = buildUndoDeleteSql(qualified, after, safePks, dialect);
                del++;
                changed.addAll(after.keySet());
            } else {
                for (String col : before.keySet()) {
                    if (!Objects.equals(before.get(col), after.get(col))) changed.add(col);
                }
                undo = buildUndoUpdateSql(qualified, before, after, safePks, dialect);
                upd++;
            }
            Map<String, Object> d = buildDiffItem(diffs.size() + 1, op, dbName, tableName, before, after, changed, undo);
            d.put("xid", ev.get("xid"));
            diffs.add(d);
            script.append(undo).append('\n');
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("diffs", diffs);
        res.put("undoScript", script.toString());
        res.put("summary", Map.of(
                "totalEvents", diffs.size(),
                "insertUndoCount", ins,
                "updateUndoCount", upd,
                "deleteUndoCount", del));
        return res;
    }

    private Map<String, Object> extractTidbLiveFlashback(DbInstance instance,
                                                         String dbName,
                                                         String tableName,
                                                         LiveFlashbackExtractRequest req,
                                                         int limit) {
        if (tableName == null || tableName.isBlank()) {
            throw new BusinessException("A0400", "TiDB 时间点闪回必须指定目标表名");
        }
        String ts = req.getTargetTimestamp() != null ? req.getTargetTimestamp().trim().replace('T', ' ') : "";
        if (!SAFE_TIMESTAMP.matcher(ts).matches()) {
            throw new BusinessException("A0400", "TiDB 闪回时间点格式非法，请使用 yyyy-MM-dd HH:mm:ss 格式");
        }
        String qualified = qualifyTable(dbName, tableName, SqlDialect.MYSQL);
        List<String> pkCols = (req.getPrimaryKeyColumns() != null && !req.getPrimaryKeyColumns().isEmpty())
                ? req.getPrimaryKeyColumns().stream().map(c -> validateIdentifier(c, "主键列")).toList()
                : List.of("id");
        String safeWhere = (req.getWhereClause() != null && !req.getWhereClause().isBlank())
                ? " WHERE " + DataArchivingService.validateFilterCondition(req.getWhereClause(), "mysql")
                : "";
        String asOfSql = "SELECT * FROM " + qualified + " AS OF TIMESTAMP '" + ts + "'" + safeWhere + " LIMIT " + limit;
        String plainSql = "SELECT * FROM " + qualified + safeWhere + " LIMIT " + limit;

        String password = dbInstanceService.resolvePassword(instance);
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase("tidb", instance.getJdbcUrl(), dbName);
        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            List<Map<String, Object>> pastRows;
            String strategyUsed = "TIDB_AS_OF_TIMESTAMP";
            try {
                pastRows = queryRowsForFlashback(conn, asOfSql, limit);
            } catch (Exception asOfEx) {
                // 回退至会话级 @@tidb_snapshot 历史读，并在 finally 中强制恢复为空
                strategyUsed = "TIDB_SESSION_SNAPSHOT";
                try (Statement st = conn.createStatement()) {
                    st.setQueryTimeout(PROBE_TIMEOUT_SEC);
                    st.execute("SET @@tidb_snapshot = '" + ts + "'");
                }
                try {
                    pastRows = queryRowsForFlashback(conn, plainSql, limit);
                } finally {
                    try (Statement st = conn.createStatement()) {
                        st.execute("SET @@tidb_snapshot = ''");
                    } catch (Exception ignored) {
                    }
                }
            }
            List<Map<String, Object>> nowRows = queryRowsForFlashback(conn, plainSql, limit);
            Map<String, Object> diff = diffSnapshotRowsByPk(dbName, tableName, pastRows, nowRows, pkCols, SqlDialect.MYSQL);
            diff.put("mode", "LIVE_" + strategyUsed);
            diff.put("targetTimestamp", ts);
            diff.put("snapshotSql", asOfSql);
            diff.put("probeStatus", "LIVE_EXTRACTED");
            return diff;
        } catch (Exception ex) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("mode", "LIVE_TIDB_SNAPSHOT");
            fallback.put("targetTimestamp", ts);
            fallback.put("snapshotSql", asOfSql);
            fallback.put("diffs", Collections.emptyList());
            fallback.put("undoScript", "-- TiDB 历史快照回查语句：\nSET @@tidb_snapshot = '" + ts + "';\n" + plainSql + ";\nSET @@tidb_snapshot = '';\n");
            fallback.put("summary", Map.of("totalEvents", 0, "insertUndoCount", 0, "updateUndoCount", 0, "deleteUndoCount", 0));
            fallback.put("probeStatus", "DEGRADED");
            fallback.put("probeMessage", "TiDB 实例不可达或快照超出 tidb_gc_life_time：" + SqlQueryService.sanitizeDbError(ex));
            return fallback;
        }
    }

    private Map<String, Object> extractPostgresLogicalFlashback(DbInstance instance,
                                                                String dialect,
                                                                String dbName,
                                                                String tableName,
                                                                LiveFlashbackExtractRequest req,
                                                                int limit) {
        String slotName = req.getSlotName() != null && !req.getSlotName().isBlank()
                ? validateIdentifier(req.getSlotName(), "逻辑复制槽名称")
                : "";
        String decoder = (req.getDecoderFormat() != null && !req.getDecoderFormat().isBlank())
                ? req.getDecoderFormat().trim().toUpperCase(Locale.ROOT)
                : "AUTO";
        List<String> pkCols = req.getPrimaryKeyColumns() != null
                ? req.getPrimaryKeyColumns().stream().filter(s -> s != null && !s.isBlank()).map(c -> validateIdentifier(c, "主键列")).toList()
                : Collections.emptyList();

        List<PgLogicalChangeRecord> records = new ArrayList<>();
        String probeStatus = "LIVE_EXTRACTED";
        String probeMessage = "已从 PostgreSQL 逻辑复制槽无损窥视（peek）变更并解析逆向 Undo SQL";

        String password = dbInstanceService.resolvePassword(instance);
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dialect, instance.getJdbcUrl(), dbName);
        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            if (slotName.isEmpty()) {
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT slot_name, plugin FROM pg_replication_slots WHERE slot_type = 'logical' LIMIT 1")) {
                    if (rs.next()) {
                        String discovered = rs.getString("slot_name");
                        String plugin = rs.getString("plugin");
                        if (discovered != null && SAFE_IDENTIFIER.matcher(discovered).matches()) {
                            slotName = discovered;
                        }
                        if ("AUTO".equals(decoder) && plugin != null) {
                            if (plugin.toLowerCase(Locale.ROOT).contains("wal2json")) decoder = "WAL2JSON";
                            else if (plugin.toLowerCase(Locale.ROOT).contains("test_decoding")) decoder = "TEST_DECODING";
                        }
                    }
                }
            }
            if (slotName.isEmpty()) {
                probeStatus = "NO_LOGICAL_SLOT";
                probeMessage = "未检测到活跃的 PostgreSQL 逻辑复制槽（请配置 wal_level=logical 并创建 wal2json / test_decoding 复制槽）";
            } else {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT lsn::text AS lsn, xid::text AS xid, data FROM pg_logical_slot_peek_changes(?, NULL, ?)")) {
                    ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
                    ps.setString(1, slotName);
                    ps.setInt(2, limit);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            records.add(new PgLogicalChangeRecord(
                                    safeString(rs.getString("lsn")),
                                    safeString(rs.getString("xid")),
                                    safeString(rs.getString("data"))));
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("实时拉取 PostgreSQL 逻辑复制槽变更降级: {}", ex.getMessage());
            probeStatus = "DEGRADED";
            probeMessage = "PostgreSQL 逻辑复制槽探测降级：" + SqlQueryService.sanitizeDbError(ex);
        }

        Map<String, Object> parsed = parsePostgresLogicalChanges(records, dbName, tableName, decoder, pkCols);
        parsed.put("mode", "LIVE_POSTGRES_LOGICAL");
        parsed.put("slotName", slotName);
        parsed.put("decoderFormat", decoder);
        parsed.put("probeStatus", probeStatus);
        parsed.put("probeMessage", probeMessage);
        return parsed;
    }

    /**
     * 纯函数解析 PostgreSQL {@code pg_logical_slot_peek_changes} 返回的 {@code wal2json}（v1/v2）与 {@code test_decoding} 变更流并生成 LIFO Undo SQL。
     */
    public static Map<String, Object> parsePostgresLogicalChanges(List<PgLogicalChangeRecord> records,
                                                                  String filterSchema,
                                                                  String filterTable,
                                                                  String decoderFormat,
                                                                  List<String> pkCols) {
        SqlDialect dialect = SqlDialect.POSTGRES;
        List<PgLogicalChangeRecord> safeRecs = records != null ? records : Collections.emptyList();
        List<String> safePks = pkCols != null
                ? pkCols.stream().filter(s -> s != null && !s.isBlank()).map(c -> validateIdentifier(c, "主键列")).toList()
                : Collections.emptyList();
        String fmt = decoderFormat != null ? decoderFormat.trim().toUpperCase(Locale.ROOT) : "AUTO";

        List<Map<String, Object>> chrono = new ArrayList<>();
        for (PgLogicalChangeRecord rec : safeRecs) {
            if (rec == null || rec.data() == null || rec.data().isBlank()) continue;
            String data = rec.data().trim();
            boolean tryJson = "WAL2JSON".equals(fmt) || ("AUTO".equals(fmt) && data.startsWith("{"));
            if (tryJson) {
                parseWal2JsonPayload(data, rec.lsn(), rec.xid(), filterSchema, filterTable, chrono);
            } else {
                parseTestDecodingLine(data, rec.lsn(), rec.xid(), filterSchema, filterTable, chrono);
            }
        }

        Collections.reverse(chrono);
        List<Map<String, Object>> diffs = new ArrayList<>(chrono.size());
        StringBuilder script = new StringBuilder("-- Pacer PostgreSQL 逻辑复制槽闪回逆向补偿脚本（按事务逆序生成）\n");
        int ins = 0, upd = 0, del = 0;

        for (Map<String, Object> ev : chrono) {
            String op = String.valueOf(ev.get("op"));
            String schema = String.valueOf(ev.getOrDefault("schema", ""));
            String tbl = String.valueOf(ev.get("table"));
            @SuppressWarnings("unchecked")
            Map<String, Object> before = (Map<String, Object>) ev.get("before");
            @SuppressWarnings("unchecked")
            Map<String, Object> after = (Map<String, Object>) ev.get("after");
            String qualified = qualifyTable(schema, tbl, dialect);

            String undo;
            List<String> changed = new ArrayList<>();
            if ("DELETE".equals(op)) {
                undo = buildUndoInsertSql(qualified, before, dialect);
                ins++;
                changed.addAll(before.keySet());
            } else if ("INSERT".equals(op)) {
                undo = buildUndoDeleteSql(qualified, after, safePks, dialect);
                del++;
                changed.addAll(after.keySet());
            } else {
                for (String col : before.keySet()) {
                    if (!Objects.equals(before.get(col), after.get(col))) changed.add(col);
                }
                undo = buildUndoUpdateSql(qualified, before, after, safePks, dialect);
                upd++;
            }
            Map<String, Object> d = buildDiffItem(diffs.size() + 1, op, schema, tbl, before, after, changed, undo);
            d.put("lsn", ev.get("lsn"));
            d.put("xid", ev.get("xid"));
            diffs.add(d);
            script.append(undo).append('\n');
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("dialect", "postgresql");
        res.put("diffs", diffs);
        res.put("undoScript", script.toString());
        res.put("summary", Map.of(
                "totalEvents", diffs.size(),
                "insertUndoCount", ins,
                "updateUndoCount", upd,
                "deleteUndoCount", del));
        return res;
    }

    private static void parseWal2JsonPayload(String json, String lsn, String xid,
                                             String filterSchema, String filterTable,
                                             List<Map<String, Object>> out) {
        try {
            JsonNode root = SHARED_JSON_MAPPER.readTree(json);
            if (root == null) return;
            // wal2json format v1: {"change": [...]}
            if (root.has("change") && root.get("change").isArray()) {
                for (JsonNode c : root.get("change")) {
                    String kind = c.path("kind").asText("").toUpperCase(Locale.ROOT);
                    String schema = c.path("schema").asText("");
                    String table = c.path("table").asText("");
                    if (!matchesPgTarget(schema, table, filterSchema, filterTable)) continue;

                    LinkedHashMap<String, Object> newCols = zipJsonColumnArrays(c.get("columnnames"), c.get("columnvalues"));
                    LinkedHashMap<String, Object> oldCols = new LinkedHashMap<>();
                    if (c.has("oldkeys")) {
                        oldCols = zipJsonColumnArrays(c.get("oldkeys").get("keynames"), c.get("oldkeys").get("keyvalues"));
                    }
                    if ("INSERT".equals(kind) || "UPDATE".equals(kind) || "DELETE".equals(kind)) {
                        Map<String, Object> ev = new LinkedHashMap<>();
                        ev.put("op", kind);
                        ev.put("schema", schema);
                        ev.put("table", table);
                        ev.put("lsn", lsn);
                        ev.put("xid", xid);
                        ev.put("before", "INSERT".equals(kind) ? Collections.emptyMap() : oldCols);
                        ev.put("after", "DELETE".equals(kind) ? Collections.emptyMap() : newCols);
                        out.add(ev);
                    }
                }
                return;
            }
            // wal2json format v2: {"action":"I|U|D","schema":"...","table":"...","columns":[...],"identity":[...]}
            String action = root.path("action").asText("").toUpperCase(Locale.ROOT);
            if ("I".equals(action) || "U".equals(action) || "D".equals(action)) {
                String op = "I".equals(action) ? "INSERT" : ("U".equals(action) ? "UPDATE" : "DELETE");
                String schema = root.path("schema").asText("");
                String table = root.path("table").asText("");
                if (!matchesPgTarget(schema, table, filterSchema, filterTable)) return;

                LinkedHashMap<String, Object> newCols = parseWal2JsonV2Cols(root.get("columns"));
                LinkedHashMap<String, Object> oldCols = parseWal2JsonV2Cols(root.get("identity"));
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("op", op);
                ev.put("schema", schema);
                ev.put("table", table);
                ev.put("lsn", lsn);
                ev.put("xid", xid);
                ev.put("before", "INSERT".equals(op) ? Collections.emptyMap() : oldCols);
                ev.put("after", "DELETE".equals(op) ? Collections.emptyMap() : newCols);
                out.add(ev);
            }
        } catch (Exception ignored) {
        }
    }

    private static LinkedHashMap<String, Object> zipJsonColumnArrays(JsonNode names, JsonNode values) {
        LinkedHashMap<String, Object> map = new LinkedHashMap<>();
        if (names == null || !names.isArray() || values == null || !values.isArray()) return map;
        int len = Math.min(names.size(), values.size());
        for (int i = 0; i < len; i++) {
            String col = names.get(i).asText("");
            if (SAFE_IDENTIFIER.matcher(col).matches()) {
                map.put(col, jsonNodeToJavaVal(values.get(i)));
            }
        }
        return map;
    }

    private static LinkedHashMap<String, Object> parseWal2JsonV2Cols(JsonNode arr) {
        LinkedHashMap<String, Object> map = new LinkedHashMap<>();
        if (arr == null || !arr.isArray()) return map;
        for (JsonNode item : arr) {
            String col = item.path("name").asText("");
            if (SAFE_IDENTIFIER.matcher(col).matches()) {
                map.put(col, jsonNodeToJavaVal(item.get("value")));
            }
        }
        return map;
    }

    private static Object jsonNodeToJavaVal(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isIntegralNumber()) return node.longValue();
        if (node.isFloatingPointNumber()) return node.decimalValue();
        if (node.isBoolean()) return node.booleanValue();
        return node.asText();
    }

    private static final Pattern PG_TEST_DECODING_HEADER = Pattern.compile(
            "^table\\s+(?:([A-Za-z0-9_$]+)\\.)?([A-Za-z0-9_$]+):\\s+(INSERT|UPDATE|DELETE):\\s*(.*)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PG_TEST_DECODING_COL = Pattern.compile(
            "([A-Za-z0-9_$]+)\\[[^\\]]+\\]:(null|'(?:''|[^'])*'|-?\\d+(?:\\.\\d+)?|true|false|\\S+)");

    private static void parseTestDecodingLine(String line, String lsn, String xid,
                                              String filterSchema, String filterTable,
                                              List<Map<String, Object>> out) {
        Matcher hm = PG_TEST_DECODING_HEADER.matcher(line.trim());
        if (!hm.matches()) return;
        String schema = hm.group(1) != null ? hm.group(1).trim() : "public";
        String table = hm.group(2).trim();
        String op = hm.group(3).trim().toUpperCase(Locale.ROOT);
        String body = hm.group(4).trim();
        if (!matchesPgTarget(schema, table, filterSchema, filterTable)) return;

        LinkedHashMap<String, Object> before = new LinkedHashMap<>();
        LinkedHashMap<String, Object> after = new LinkedHashMap<>();

        if ("UPDATE".equals(op)) {
            int newTupleIdx = body.indexOf("new-tuple:");
            if (newTupleIdx >= 0) {
                String oldPart = body.substring(0, newTupleIdx).replace("old-key:", "").trim();
                String newPart = body.substring(newTupleIdx + "new-tuple:".length()).trim();
                before = parseTestDecodingCols(oldPart);
                after = parseTestDecodingCols(newPart);
            } else {
                after = parseTestDecodingCols(body);
                before = new LinkedHashMap<>(after);
            }
        } else if ("DELETE".equals(op)) {
            before = parseTestDecodingCols(body);
        } else {
            after = parseTestDecodingCols(body);
        }

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("op", op);
        ev.put("schema", schema);
        ev.put("table", table);
        ev.put("lsn", lsn);
        ev.put("xid", xid);
        ev.put("before", before);
        ev.put("after", after);
        out.add(ev);
    }

    private static LinkedHashMap<String, Object> parseTestDecodingCols(String segment) {
        LinkedHashMap<String, Object> cols = new LinkedHashMap<>();
        Matcher m = PG_TEST_DECODING_COL.matcher(segment);
        while (m.find()) {
            String col = m.group(1);
            String rawVal = m.group(2);
            if (!SAFE_IDENTIFIER.matcher(col).matches()) continue;
            Object val;
            if ("null".equalsIgnoreCase(rawVal)) {
                val = null;
            } else if (rawVal.startsWith("'") && rawVal.endsWith("'") && rawVal.length() >= 2) {
                val = rawVal.substring(1, rawVal.length() - 1).replace("''", "'");
            } else if (rawVal.matches("^-?\\d+$")) {
                val = Long.parseLong(rawVal);
            } else if (rawVal.matches("^-?\\d+\\.\\d+$")) {
                val = new BigDecimal(rawVal);
            } else if ("true".equalsIgnoreCase(rawVal) || "false".equalsIgnoreCase(rawVal)) {
                val = Boolean.parseBoolean(rawVal);
            } else {
                val = rawVal;
            }
            cols.put(col, val);
        }
        return cols;
    }

    private static boolean matchesPgTarget(String schema, String table, String filterSchema, String filterTable) {
        if (table == null || table.isBlank() || !SAFE_IDENTIFIER.matcher(table).matches()) return false;
        if (filterTable != null && !filterTable.isBlank() && !filterTable.equalsIgnoreCase(table)) return false;
        if (filterSchema != null && !filterSchema.isBlank() && schema != null && !schema.isBlank()
                && !"public".equalsIgnoreCase(schema) && !filterSchema.equalsIgnoreCase(schema)) {
            return false;
        }
        return true;
    }

    private static String stripSqlComments(String sql) {
        if (sql == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : sql.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("--")) {
                sb.append(t).append('\n');
            }
        }
        return sb.toString().trim();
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

    public record SourcePushdownPlan(String sourceAlias,
                                     String baseSql,
                                     String optimizedSql,
                                     List<String> pushedColumns,
                                     List<String> pushedPredicates,
                                     boolean pushdownApplied,
                                     String reason) {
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

        // 先行校验联邦 SQL 必须为单条只读 SELECT（兼容 WITH CTE、UNION/INTERSECT/EXCEPT 与窗口函数）
        parseFederatedSelectStatement(req.getFederatedSql());

        Map<String, InMemoryTable> memTables = new LinkedHashMap<>();
        List<Map<String, Object>> sourceStats = new ArrayList<>();
        Map<String, String> allMaskedCols = new LinkedHashMap<>();
        List<Map<String, Object>> pushdownPlans = new ArrayList<>();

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

            SourcePushdownPlan pushdownPlan = planSourcePushdown(
                    req.getFederatedSql(), alias, spec.getTableOrSql(), dbName, dbType);
            String sourceSql = pushdownPlan.optimizedSql();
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
            stat.put("pushdownApplied", pushdownPlan.pushdownApplied());
            stat.put("pushedColumns", pushdownPlan.pushedColumns());
            stat.put("pushedPredicates", pushdownPlan.pushedPredicates());
            stat.put("executedSourceSql", sourceSql);
            sourceStats.add(stat);

            Map<String, Object> pd = new LinkedHashMap<>();
            pd.put("alias", alias);
            pd.put("pushdownApplied", pushdownPlan.pushdownApplied());
            pd.put("pushedColumns", pushdownPlan.pushedColumns());
            pd.put("pushedPredicates", pushdownPlan.pushedPredicates());
            pd.put("optimizedSql", sourceSql);
            pd.put("reason", pushdownPlan.reason());
            pushdownPlans.add(pd);
        }

        int finalLimit = req.getLimit() != null
                ? Math.max(1, Math.min(req.getLimit(), MAX_FEDERATED_SOURCE_ROWS))
                : 1000;

        Map<String, Object> computed = executeInMemoryFederatedSql(memTables, req.getFederatedSql(), finalLimit);
        computed.put("success", true);
        computed.put("durationMs", System.currentTimeMillis() - startMs);
        computed.put("sourceStats", sourceStats);
        computed.put("pushdownPlans", pushdownPlans);
        computed.put("maskedColumns", allMaskedCols);
        return computed;
    }

    /**
     * 纯函数规划单源远端下推：对普通表数据源自动提取仅属于该源的列投影与 WHERE 等值/范围/IN 谓词下推至远端实例，
     * 显著降低跨实例拉取行数与网络开销（对 OUTER JOIN 可空侧与含子查询谓词保持保守不下推）。
     */
    public static SourcePushdownPlan planSourcePushdown(String federatedSql,
                                                        String sourceAlias,
                                                        String tableOrSql,
                                                        String dbName,
                                                        String dbType) {
        String baseSql = buildSafeSourceQueryStatic(tableOrSql, dbName, dbType);
        if (tableOrSql == null || federatedSql == null || federatedSql.isBlank() || sourceAlias == null || sourceAlias.isBlank()) {
            return new SourcePushdownPlan(sourceAlias, baseSql, baseSql, Collections.emptyList(), Collections.emptyList(), false, "非普通表源跳过下推");
        }
        String trimmedSrc = tableOrSql.trim();
        SqlDialect dialect = toSqlDialect(dbType);
        String qualifiedTable;
        if (SAFE_IDENTIFIER.matcher(trimmedSrc).matches()) {
            qualifiedTable = qualifyTable(dbName, trimmedSrc, dialect);
        } else if (trimmedSrc.matches("^[A-Za-z0-9_$]{1,64}\\.[A-Za-z0-9_$]{1,64}$")) {
            String[] parts = trimmedSrc.split("\\.");
            qualifiedTable = qualifyTable(parts[0], parts[1], dialect);
        } else {
            return new SourcePushdownPlan(sourceAlias, baseSql, baseSql, Collections.emptyList(), Collections.emptyList(), false, "自定义子查询源保持原 SQL 执行");
        }

        SQLSelectStatement selectStmt;
        try {
            selectStmt = parseFederatedSelectStatement(federatedSql);
        } catch (Exception e) {
            return new SourcePushdownPlan(sourceAlias, baseSql, baseSql, Collections.emptyList(), Collections.emptyList(), false, "联邦语句解析跳过下推");
        }
        if (selectStmt.getSelect().getWithSubQuery() != null
                || !(selectStmt.getSelect().getQuery() instanceof SQLSelectQueryBlock qb)
                || qb.getFrom() == null) {
            return new SourcePushdownPlan(sourceAlias, baseSql, baseSql, Collections.emptyList(), Collections.emptyList(), false, "CTE 或集合查询保守拉取基础表");
        }

        String targetKey = sourceAlias.trim().toLowerCase(Locale.ROOT);
        Map<String, String> localAliasToSource = new LinkedHashMap<>();
        Set<String> nullableOuterLocalAliases = new HashSet<>();
        boolean[] hasComplexFrom = {false};
        collectSourceBindingsForPushdown(qb.getFrom(), false, localAliasToSource, nullableOuterLocalAliases, hasComplexFrom);
        if (hasComplexFrom[0]) {
            return new SourcePushdownPlan(sourceAlias, baseSql, baseSql, Collections.emptyList(), Collections.emptyList(), false, "嵌套派生表保守跳过下推");
        }

        Set<String> matchingLocalAliases = new LinkedHashSet<>();
        for (Map.Entry<String, String> e : localAliasToSource.entrySet()) {
            if (e.getValue().equals(targetKey)) {
                matchingLocalAliases.add(e.getKey());
            }
        }
        if (matchingLocalAliases.size() != 1) {
            return new SourcePushdownPlan(sourceAlias, baseSql, baseSql, Collections.emptyList(), Collections.emptyList(), false, "数据源未在主 FROM 中唯一绑定");
        }
        String localAlias = matchingLocalAliases.iterator().next();
        boolean singleSource = localAliasToSource.size() == 1;
        boolean nullableOuterSide = nullableOuterLocalAliases.contains(localAlias);

        // 1. 收集列投影下推
        LinkedHashSet<String> neededCols = new LinkedHashSet<>();
        boolean[] cannotPruneCols = {false};
        Set<String> declaredSelectAliases = new HashSet<>();
        for (SQLSelectItem si : qb.getSelectList()) {
            if (si.getAlias() != null && !si.getAlias().isBlank()) {
                declaredSelectAliases.add(stripIdentQuotes(si.getAlias()).toLowerCase(Locale.ROOT));
            }
        }

        qb.accept(new com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLAllColumnExpr x) {
                // COUNT(*) 不妨碍列裁剪；仅 SELECT * 禁止列裁剪
                if (!(x.getParent() instanceof SQLAggregateExpr)) {
                    cannotPruneCols[0] = true;
                }
                return false;
            }

            @Override
            public boolean visit(SQLPropertyExpr prop) {
                String owner = prop.getOwnernName() != null ? stripIdentQuotes(prop.getOwnernName()).toLowerCase(Locale.ROOT) : "";
                String col = stripIdentQuotes(prop.getName());
                if ("*".equals(col)) {
                    if (owner.equals(localAlias) || owner.equals(targetKey)) {
                        cannotPruneCols[0] = true;
                    }
                    return false;
                }
                if (owner.equals(localAlias) || owner.equals(targetKey)) {
                    if (SAFE_IDENTIFIER.matcher(col).matches()) {
                        neededCols.add(col);
                    } else {
                        cannotPruneCols[0] = true;
                    }
                }
                return false;
            }

            @Override
            public boolean visit(SQLIdentifierExpr id) {
                com.alibaba.druid.sql.ast.SQLObject parent = id.getParent();
                if (parent instanceof SQLExprTableSource || parent instanceof SQLPropertyExpr) {
                    return false;
                }
                String col = stripIdentQuotes(id.getName());
                String lower = col.toLowerCase(Locale.ROOT);
                if ("true".equals(lower) || "false".equals(lower) || "null".equals(lower) || declaredSelectAliases.contains(lower)) {
                    return false;
                }
                if (singleSource) {
                    if (SAFE_IDENTIFIER.matcher(col).matches()) {
                        neededCols.add(col);
                    } else {
                        cannotPruneCols[0] = true;
                    }
                } else {
                    cannotPruneCols[0] = true;
                }
                return false;
            }
        });

        List<String> pushedColumns = (!cannotPruneCols[0] && !neededCols.isEmpty())
                ? new ArrayList<>(neededCols) : Collections.emptyList();

        // 2. 收集单源安全 WHERE 谓词下推（仅当非 OUTER JOIN 可空侧时安全下推）
        List<String> pushedPredicates = new ArrayList<>();
        if (!nullableOuterSide && qb.getWhere() != null) {
            List<SQLExpr> conjuncts = new ArrayList<>();
            flattenAndConjuncts(qb.getWhere(), conjuncts);
            for (SQLExpr c : conjuncts) {
                String rendered = renderPushdownPredicate(c, localAlias, targetKey, singleSource, dialect);
                if (rendered != null && !rendered.isBlank()) {
                    pushedPredicates.add(rendered);
                }
            }
        }

        if (pushedColumns.isEmpty() && pushedPredicates.isEmpty()) {
            return new SourcePushdownPlan(sourceAlias, baseSql, baseSql, Collections.emptyList(), Collections.emptyList(), false, "无安全可下推列或单源谓词");
        }

        StringBuilder sb = new StringBuilder("SELECT ");
        if (!pushedColumns.isEmpty()) {
            List<String> qCols = new ArrayList<>(pushedColumns.size());
            for (String c : pushedColumns) {
                qCols.add(quoteIdent(c, dialect));
            }
            sb.append(String.join(", ", qCols));
        } else {
            sb.append("*");
        }
        sb.append(" FROM ").append(qualifiedTable);
        if (!pushedPredicates.isEmpty()) {
            sb.append(" WHERE ").append(String.join(" AND ", pushedPredicates));
        }
        String candidateSql = sb.toString();
        try {
            SqlQueryService.validateReadOnlySql(candidateSql, false, dbType);
            String reason = (!pushedColumns.isEmpty() ? "已裁剪投影 " + pushedColumns.size() + " 列" : "")
                    + (!pushedColumns.isEmpty() && !pushedPredicates.isEmpty() ? "，" : "")
                    + (!pushedPredicates.isEmpty() ? "已下推 " + pushedPredicates.size() + " 条单源 WHERE 过滤谓词" : "");
            return new SourcePushdownPlan(sourceAlias, baseSql, candidateSql, pushedColumns, pushedPredicates, true, reason);
        } catch (Exception ex) {
            return new SourcePushdownPlan(sourceAlias, baseSql, baseSql, Collections.emptyList(), Collections.emptyList(), false, "下推 SQL 未通过只读校验已回退");
        }
    }

    private static void collectSourceBindingsForPushdown(SQLTableSource source,
                                                         boolean nullableSide,
                                                         Map<String, String> localAliasToSource,
                                                         Set<String> nullableOuterLocalAliases,
                                                         boolean[] hasComplexFrom) {
        if (source instanceof SQLExprTableSource ts) {
            String srcName = stripIdentQuotes(ts.getTableName()).toLowerCase(Locale.ROOT);
            String localAlias = (ts.getAlias() != null && !ts.getAlias().isBlank())
                    ? stripIdentQuotes(ts.getAlias()).toLowerCase(Locale.ROOT)
                    : srcName;
            localAliasToSource.put(localAlias, srcName);
            if (nullableSide) {
                nullableOuterLocalAliases.add(localAlias);
            }
        } else if (source instanceof SQLJoinTableSource j) {
            SQLJoinTableSource.JoinType jt = j.getJoinType();
            boolean leftNull = nullableSide
                    || jt == SQLJoinTableSource.JoinType.RIGHT_OUTER_JOIN
                    || jt == SQLJoinTableSource.JoinType.FULL_OUTER_JOIN;
            boolean rightNull = nullableSide
                    || jt == SQLJoinTableSource.JoinType.LEFT_OUTER_JOIN
                    || jt == SQLJoinTableSource.JoinType.FULL_OUTER_JOIN;
            collectSourceBindingsForPushdown(j.getLeft(), leftNull, localAliasToSource, nullableOuterLocalAliases, hasComplexFrom);
            collectSourceBindingsForPushdown(j.getRight(), rightNull, localAliasToSource, nullableOuterLocalAliases, hasComplexFrom);
        } else {
            hasComplexFrom[0] = true;
        }
    }

    private static String renderPushdownPredicate(SQLExpr expr,
                                                  String localAlias,
                                                  String sourceAlias,
                                                  boolean singleSource,
                                                  SqlDialect dialect) {
        if (expr == null) return null;
        // 仅允许确定性、单源、无子查询、无聚合/窗口函数的安全谓词下推
        boolean[] unsafe = {false};
        int[] colCount = {0};
        expr.accept(new com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLQueryExpr x) { unsafe[0] = true; return false; }
            @Override
            public boolean visit(SQLInSubQueryExpr x) { unsafe[0] = true; return false; }
            @Override
            public boolean visit(SQLExistsExpr x) { unsafe[0] = true; return false; }
            @Override
            public boolean visit(SQLAggregateExpr x) { unsafe[0] = true; return false; }
            @Override
            public boolean visit(SQLMethodInvokeExpr x) { unsafe[0] = true; return false; }
            @Override
            public boolean visit(SQLPropertyExpr prop) {
                String owner = prop.getOwnernName() != null ? stripIdentQuotes(prop.getOwnernName()).toLowerCase(Locale.ROOT) : "";
                String col = stripIdentQuotes(prop.getName());
                if ((!owner.equals(localAlias) && !owner.equals(sourceAlias)) || !SAFE_IDENTIFIER.matcher(col).matches()) {
                    unsafe[0] = true;
                    return false;
                }
                colCount[0]++;
                return false;
            }
            @Override
            public boolean visit(SQLIdentifierExpr id) {
                if (id.getParent() instanceof SQLPropertyExpr) return false;
                String name = stripIdentQuotes(id.getName());
                String lower = name.toLowerCase(Locale.ROOT);
                if ("true".equals(lower) || "false".equals(lower) || "null".equals(lower)) return false;
                if (!singleSource || !SAFE_IDENTIFIER.matcher(name).matches()) {
                    unsafe[0] = true;
                    return false;
                }
                colCount[0]++;
                return false;
            }
        });
        if (unsafe[0] || colCount[0] == 0) {
            return null;
        }
        return renderSimplePredicateSql(expr, dialect);
    }

    private static String renderSimplePredicateSql(SQLExpr expr, SqlDialect dialect) {
        if (expr instanceof SQLPropertyExpr prop) {
            return quoteIdent(stripIdentQuotes(prop.getName()), dialect);
        }
        if (expr instanceof SQLIdentifierExpr id) {
            String n = stripIdentQuotes(id.getName());
            if ("true".equalsIgnoreCase(n) || "false".equalsIgnoreCase(n) || "null".equalsIgnoreCase(n)) {
                return n.toUpperCase(Locale.ROOT);
            }
            return quoteIdent(n, dialect);
        }
        if (expr instanceof SQLNullExpr) return "NULL";
        if (expr instanceof SQLCharExpr s) return SqlLiteral.of(s.getText(), dialect);
        if (expr instanceof SQLNCharExpr s) return SqlLiteral.of(s.getText(), dialect);
        if (expr instanceof SQLIntegerExpr i) return String.valueOf(i.getNumber());
        if (expr instanceof SQLNumberExpr n) return String.valueOf(n.getNumber());
        if (expr instanceof SQLBooleanExpr b) return b.getBooleanValue() ? "TRUE" : "FALSE";
        if (expr instanceof SQLUnaryExpr u && u.getOperator() == SQLUnaryOperator.Negative) {
            String inner = renderSimplePredicateSql(u.getExpr(), dialect);
            return inner != null ? ("-" + inner) : null;
        }
        if (expr instanceof SQLNotExpr n) {
            String inner = renderSimplePredicateSql(n.getExpr(), dialect);
            return inner != null ? ("NOT (" + inner + ")") : null;
        }
        if (expr instanceof SQLBetweenExpr bw) {
            String t = renderSimplePredicateSql(bw.getTestExpr(), dialect);
            String b = renderSimplePredicateSql(bw.getBeginExpr(), dialect);
            String e = renderSimplePredicateSql(bw.getEndExpr(), dialect);
            if (t == null || b == null || e == null) return null;
            return "(" + t + (bw.isNot() ? " NOT BETWEEN " : " BETWEEN ") + b + " AND " + e + ")";
        }
        if (expr instanceof SQLInListExpr inList) {
            String t = renderSimplePredicateSql(inList.getExpr(), dialect);
            if (t == null || inList.getTargetList() == null || inList.getTargetList().isEmpty()) return null;
            List<String> items = new ArrayList<>();
            for (SQLExpr it : inList.getTargetList()) {
                String r = renderSimplePredicateSql(it, dialect);
                if (r == null) return null;
                items.add(r);
            }
            return "(" + t + (inList.isNot() ? " NOT IN (" : " IN (") + String.join(", ", items) + "))";
        }
        if (expr instanceof SQLBinaryOpExpr bin) {
            String l = renderSimplePredicateSql(bin.getLeft(), dialect);
            String r = renderSimplePredicateSql(bin.getRight(), dialect);
            if (l == null || r == null) return null;
            String op = switch (bin.getOperator()) {
                case Equality -> "=";
                case NotEqual, LessThanOrGreater -> "<>";
                case LessThan -> "<";
                case LessThanOrEqual -> "<=";
                case GreaterThan -> ">";
                case GreaterThanOrEqual -> ">=";
                case Is -> "IS";
                case IsNot -> "IS NOT";
                case Like -> "LIKE";
                case NotLike -> "NOT LIKE";
                case BooleanAnd -> "AND";
                case BooleanOr -> "OR";
                default -> null;
            };
            if (op == null) return null;
            return "(" + l + " " + op + " " + r + ")";
        }
        return null;
    }

    private String buildSafeSourceQuery(String tableOrSql, String dbName, String dbType) {
        return buildSafeSourceQueryStatic(tableOrSql, dbName, dbType);
    }

    private static String buildSafeSourceQueryStatic(String tableOrSql, String dbName, String dbType) {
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

    private static SQLSelectStatement parseFederatedSelectStatement(String federatedSql) {
        String clean = SqlQueryService.stripLeadingComments(federatedSql);
        // 优先 MySQL 方言校验与解析；若包含 INTERSECT / EXCEPT 或 PostgreSQL 语法则回退 PostgreSQL 严格只读 AST 校验
        try {
            SqlQueryService.validateReadOnlySql(federatedSql, false, "mysql");
            List<SQLStatement> stmts = SQLUtils.parseStatements(clean, DbType.mysql);
            if (stmts != null && stmts.size() == 1 && stmts.get(0) instanceof SQLSelectStatement selectStmt) {
                return selectStmt;
            }
        } catch (BusinessException be) {
            String upper = clean.toUpperCase(Locale.ROOT);
            boolean mayNeedPgParser = upper.contains("INTERSECT") || upper.contains("EXCEPT") || upper.contains("OVER");
            if (!mayNeedPgParser) {
                throw be;
            }
            SqlQueryService.validateReadOnlySql(federatedSql, false, "postgresql");
            List<SQLStatement> stmts = SQLUtils.parseStatements(clean, DbType.postgresql);
            if (stmts != null && stmts.size() == 1 && stmts.get(0) instanceof SQLSelectStatement selectStmt) {
                return selectStmt;
            }
            throw be;
        }
        throw new BusinessException("A0400", "联邦查询仅支持单条 SELECT 语句");
    }

    private record QueryEvalOutput(List<String> columns, List<Map<String, Object>> rows) {
    }

    private record WindowEvalContext(Map<SQLAggregateExpr, Object[]> valuesByExpr, int rowIndex) {
        Object lookup(SQLAggregateExpr expr) {
            if (valuesByExpr == null) return null;
            Object[] arr = valuesByExpr.get(expr);
            return (arr != null && rowIndex >= 0 && rowIndex < arr.length) ? arr[rowIndex] : null;
        }
    }

    /**
     * 纯 Java 内存关系型 SQL 执行引擎（零外部依赖，支持 WITH 串行 CTE、UNION / UNION ALL / INTERSECT / EXCEPT、
     * 窗口函数 ROW_NUMBER / RANK / DENSE_RANK / SUM / AVG / COUNT / MIN / MAX OVER (PARTITION BY ... ORDER BY ...)、
     * INNER/LEFT/RIGHT/CROSS JOIN + HashJoin、WHERE 过滤、GROUP BY + HAVING、DISTINCT、ORDER BY、LIMIT/OFFSET）
     */
    public static Map<String, Object> executeInMemoryFederatedSql(Map<String, InMemoryTable> tables,
                                                                  String federatedSql,
                                                                  int maxResultRows) {
        SQLSelectStatement selectStmt = parseFederatedSelectStatement(federatedSql);

        // 统一将表字典转为大小写无关可变工作表集合（供 WITH CTE 串行物化注册）
        Map<String, InMemoryTable> workingTables = new LinkedHashMap<>();
        if (tables != null) {
            for (Map.Entry<String, InMemoryTable> e : tables.entrySet()) {
                workingTables.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
            }
        }

        // 0. 串行物化 WITH CTE（支持后续 CTE 引用前序 CTE 与主查询引用任意 CTE）
        SQLWithSubqueryClause withClause = selectStmt.getSelect().getWithSubQuery();
        if (withClause != null && withClause.getEntries() != null) {
            for (SQLWithSubqueryClause.Entry entry : withClause.getEntries()) {
                if (entry == null || entry.getSubQuery() == null) continue;
                String cteAlias = stripIdentQuotes(entry.getAlias()).toLowerCase(Locale.ROOT);
                if (cteAlias.isEmpty()) continue;
                QueryEvalOutput cteOut = executeSelectQuery(
                        entry.getSubQuery().getQuery(),
                        workingTables,
                        MAX_JOIN_INTERMEDIATE_ROWS,
                        entry.getSubQuery().getOrderBy(),
                        entry.getSubQuery().getLimit());
                List<String> cteCols = cteOut.columns();
                List<Map<String, Object>> cteRows = cteOut.rows();
                if (entry.getColumns() != null && !entry.getColumns().isEmpty()
                        && entry.getColumns().size() == cteCols.size()) {
                    List<String> renamedCols = new ArrayList<>(cteCols.size());
                    for (com.alibaba.druid.sql.ast.SQLName colName : entry.getColumns()) {
                        renamedCols.add(stripIdentQuotes(colName.getSimpleName()));
                    }
                    List<Map<String, Object>> remappedRows = new ArrayList<>(cteRows.size());
                    for (Map<String, Object> oldRow : cteRows) {
                        LinkedHashMap<String, Object> nr = new LinkedHashMap<>();
                        for (int i = 0; i < renamedCols.size(); i++) {
                            nr.put(renamedCols.get(i), oldRow.get(cteCols.get(i)));
                        }
                        remappedRows.add(nr);
                    }
                    cteCols = renamedCols;
                    cteRows = remappedRows;
                }
                workingTables.put(cteAlias, new InMemoryTable(cteAlias, cteCols, cteRows));
            }
        }

        int boundedLimit = Math.max(1, Math.min(maxResultRows, MAX_FEDERATED_SOURCE_ROWS));
        QueryEvalOutput finalOut = executeSelectQuery(
                selectStmt.getSelect().getQuery(),
                workingTables,
                boundedLimit,
                selectStmt.getSelect().getOrderBy(),
                selectStmt.getSelect().getLimit());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", finalOut.columns());
        out.put("rows", finalOut.rows());
        out.put("totalRows", finalOut.rows().size());
        return out;
    }

    private static QueryEvalOutput executeSelectQuery(SQLSelectQuery query,
                                                      Map<String, InMemoryTable> workingTables,
                                                      int maxResultRows,
                                                      SQLOrderBy outerOrderBy,
                                                      SQLLimit outerLimit) {
        if (query instanceof SQLUnionQuery uq) {
            return executeUnionQuery(uq, workingTables, maxResultRows, outerOrderBy, outerLimit);
        }
        if (query instanceof SQLSelectQueryBlock qb) {
            return executeSelectQueryBlock(qb, workingTables, maxResultRows, outerOrderBy, outerLimit);
        }
        throw new BusinessException("A0400", "当前联邦执行引擎不支持该查询节点类型");
    }

    private static QueryEvalOutput executeUnionQuery(SQLUnionQuery uq,
                                                     Map<String, InMemoryTable> workingTables,
                                                     int maxResultRows,
                                                     SQLOrderBy outerOrderBy,
                                                     SQLLimit outerLimit) {
        QueryEvalOutput leftOut = executeSelectQuery(uq.getLeft(), workingTables, MAX_JOIN_INTERMEDIATE_ROWS, null, null);
        QueryEvalOutput rightOut = executeSelectQuery(uq.getRight(), workingTables, MAX_JOIN_INTERMEDIATE_ROWS, null, null);

        List<String> outCols = leftOut.columns();
        if (outCols.size() != rightOut.columns().size()) {
            throw new BusinessException("A0400", "集合查询（UNION/INTERSECT/EXCEPT）左右两侧列数不一致："
                    + outCols.size() + " vs " + rightOut.columns().size());
        }

        // 将右侧行按列位置对齐至左侧列名
        List<Map<String, Object>> alignedRight = new ArrayList<>(rightOut.rows().size());
        for (Map<String, Object> rRow : rightOut.rows()) {
            LinkedHashMap<String, Object> mapped = new LinkedHashMap<>(outCols.size() * 2);
            for (int i = 0; i < outCols.size(); i++) {
                mapped.put(outCols.get(i), rRow.get(rightOut.columns().get(i)));
            }
            alignedRight.add(mapped);
        }

        SQLUnionOperator op = uq.getOperator() != null ? uq.getOperator() : SQLUnionOperator.UNION;
        List<Map<String, Object>> combined = new ArrayList<>();

        switch (op) {
            case UNION_ALL -> {
                combined.addAll(leftOut.rows());
                combined.addAll(alignedRight);
            }
            case UNION, DISTINCT -> {
                LinkedHashMap<List<Object>, Map<String, Object>> uniq = new LinkedHashMap<>();
                for (Map<String, Object> r : leftOut.rows()) {
                    uniq.putIfAbsent(buildRowTupleKey(r, outCols), r);
                }
                for (Map<String, Object> r : alignedRight) {
                    uniq.putIfAbsent(buildRowTupleKey(r, outCols), r);
                }
                combined.addAll(uniq.values());
            }
            case INTERSECT -> {
                Set<List<Object>> rightKeys = new HashSet<>();
                for (Map<String, Object> r : alignedRight) {
                    rightKeys.add(buildRowTupleKey(r, outCols));
                }
                LinkedHashMap<List<Object>, Map<String, Object>> uniq = new LinkedHashMap<>();
                for (Map<String, Object> r : leftOut.rows()) {
                    List<Object> k = buildRowTupleKey(r, outCols);
                    if (rightKeys.contains(k)) {
                        uniq.putIfAbsent(k, r);
                    }
                }
                combined.addAll(uniq.values());
            }
            case INTERSECT_ALL -> {
                Map<List<Object>, Integer> rightCounts = new HashMap<>();
                for (Map<String, Object> r : alignedRight) {
                    rightCounts.merge(buildRowTupleKey(r, outCols), 1, Integer::sum);
                }
                for (Map<String, Object> r : leftOut.rows()) {
                    List<Object> k = buildRowTupleKey(r, outCols);
                    int rem = rightCounts.getOrDefault(k, 0);
                    if (rem > 0) {
                        combined.add(r);
                        rightCounts.put(k, rem - 1);
                    }
                }
            }
            case EXCEPT, MINUS -> {
                Set<List<Object>> rightKeys = new HashSet<>();
                for (Map<String, Object> r : alignedRight) {
                    rightKeys.add(buildRowTupleKey(r, outCols));
                }
                LinkedHashMap<List<Object>, Map<String, Object>> uniq = new LinkedHashMap<>();
                for (Map<String, Object> r : leftOut.rows()) {
                    List<Object> k = buildRowTupleKey(r, outCols);
                    if (!rightKeys.contains(k)) {
                        uniq.putIfAbsent(k, r);
                    }
                }
                combined.addAll(uniq.values());
            }
            case EXCEPT_ALL -> {
                Map<List<Object>, Integer> rightCounts = new HashMap<>();
                for (Map<String, Object> r : alignedRight) {
                    rightCounts.merge(buildRowTupleKey(r, outCols), 1, Integer::sum);
                }
                for (Map<String, Object> r : leftOut.rows()) {
                    List<Object> k = buildRowTupleKey(r, outCols);
                    int rem = rightCounts.getOrDefault(k, 0);
                    if (rem > 0) {
                        rightCounts.put(k, rem - 1);
                    } else {
                        combined.add(r);
                    }
                }
            }
            default -> throw new BusinessException("A0400", "不支持的集合运算符：" + op);
        }

        if (combined.size() > MAX_JOIN_INTERMEDIATE_ROWS) {
            combined = new ArrayList<>(combined.subList(0, MAX_JOIN_INTERMEDIATE_ROWS));
        }

        SQLOrderBy effectiveOrder = uq.getOrderBy() != null ? uq.getOrderBy() : outerOrderBy;
        applyProjectedOrderBy(combined, effectiveOrder);
        SQLLimit effectiveLimitNode = uq.getLimit() != null ? uq.getLimit() : outerLimit;
        List<Map<String, Object>> finalRows = applyProjectedLimit(combined, effectiveLimitNode, maxResultRows);
        return new QueryEvalOutput(outCols, finalRows);
    }

    private static List<Object> buildRowTupleKey(Map<String, Object> row, List<String> cols) {
        List<Object> key = new ArrayList<>(cols.size());
        for (String c : cols) {
            key.add(normalizeGroupKeyValue(row.get(c)));
        }
        return key;
    }

    private static QueryEvalOutput executeSelectQueryBlock(SQLSelectQueryBlock qb,
                                                           Map<String, InMemoryTable> normTables,
                                                           int maxResultRows,
                                                           SQLOrderBy outerOrderBy,
                                                           SQLLimit outerLimit) {
        if (qb.getFrom() == null) {
            throw new BusinessException("A0400", "联邦查询必须包含 FROM 数据源别名");
        }

        // 1. 执行 FROM 与树形 JOIN（优先 Hash Join，支持派生表子查询）
        JoinEvalResult joinRes = evaluateTableSource(qb.getFrom(), normTables);

        // 2. WHERE 谓词过滤
        List<JoinedRow> filtered = new ArrayList<>(joinRes.rows.size());
        SQLExpr where = qb.getWhere();
        for (JoinedRow jr : joinRes.rows) {
            if (where == null || isTruthy(evalRowExpr(where, jr, Collections.emptyMap()))) {
                filtered.add(jr);
            }
        }

        // 3. 检测是否聚合查询（GROUP BY 或非窗口聚合函数）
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

            List<List<JoinedRow>> groupBuckets = new ArrayList<>();
            SQLExpr having = groupBy != null ? groupBy.getHaving() : null;
            for (List<JoinedRow> bucket : groups.values()) {
                if (having == null || isTruthy(evalGroupExpr(having, bucket, Collections.emptyMap(), null))) {
                    groupBuckets.add(bucket);
                }
            }

            Map<SQLAggregateExpr, Object[]> windowValues = precomputeWindowFunctionsOnGroups(selectItems, groupBuckets);
            List<String> itemNames = resolveSelectItemOutputNames(selectItems, joinRes);
            outColumns.addAll(itemNames);

            for (int rowIdx = 0; rowIdx < groupBuckets.size(); rowIdx++) {
                List<JoinedRow> groupRows = groupBuckets.get(rowIdx);
                WindowEvalContext winCtx = windowValues.isEmpty() ? null : new WindowEvalContext(windowValues, rowIdx);
                LinkedHashMap<String, Object> outRow = new LinkedHashMap<>();
                Map<String, Object> aliasValues = new LinkedHashMap<>();
                for (int i = 0; i < selectItems.size(); i++) {
                    SQLSelectItem item = selectItems.get(i);
                    String outName = itemNames.get(i);
                    Object val = evalGroupExpr(item.getExpr(), groupRows, aliasValues, winCtx);
                    outRow.put(outName, val);
                    aliasValues.put(outName.toLowerCase(Locale.ROOT), val);
                }
                projectedRows.add(outRow);
            }
        } else {
            // 非聚合投影：预计算窗口函数并展开 * / alias.*
            Map<SQLAggregateExpr, Object[]> windowValues = precomputeWindowFunctionsOnRows(selectItems, filtered);
            List<ExpandedProjection> projections = expandSelectProjections(selectItems, joinRes);
            for (ExpandedProjection p : projections) {
                outColumns.add(p.outputName);
            }
            for (int rowIdx = 0; rowIdx < filtered.size(); rowIdx++) {
                JoinedRow jr = filtered.get(rowIdx);
                WindowEvalContext winCtx = windowValues.isEmpty() ? null : new WindowEvalContext(windowValues, rowIdx);
                LinkedHashMap<String, Object> outRow = new LinkedHashMap<>();
                Map<String, Object> aliasValues = new LinkedHashMap<>();
                for (ExpandedProjection p : projections) {
                    Object val = p.directAlias != null
                            ? jr.get(p.directAlias, p.directCol)
                            : evalRowExpr(p.expr, jr, aliasValues, winCtx);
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
                uniq.putIfAbsent(buildRowTupleKey(row, outColumns), row);
            }
            projectedRows = new ArrayList<>(uniq.values());
        }

        // 5. ORDER BY 排序
        SQLOrderBy orderBy = qb.getOrderBy() != null ? qb.getOrderBy() : outerOrderBy;
        applyProjectedOrderBy(projectedRows, orderBy);

        // 6. LIMIT / OFFSET 截断
        SQLLimit sqlLimit = qb.getLimit() != null ? qb.getLimit() : outerLimit;
        List<Map<String, Object>> finalRows = applyProjectedLimit(projectedRows, sqlLimit, maxResultRows);
        return new QueryEvalOutput(outColumns, finalRows);
    }

    private static void applyProjectedOrderBy(List<Map<String, Object>> projectedRows, SQLOrderBy orderBy) {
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
    }

    private static List<Map<String, Object>> applyProjectedLimit(List<Map<String, Object>> projectedRows,
                                                                 SQLLimit sqlLimit,
                                                                 int maxResultRows) {
        int offset = 0;
        int effectiveLimit = Math.max(1, maxResultRows);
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
        if (offset >= projectedRows.size()) {
            return Collections.emptyList();
        }
        int endIdx = Math.min(projectedRows.size(), offset + effectiveLimit);
        return new ArrayList<>(projectedRows.subList(offset, endIdx));
    }

    private static List<SQLAggregateExpr> collectWindowExpressions(List<SQLSelectItem> items) {
        List<SQLAggregateExpr> windows = new ArrayList<>();
        com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter collector = new com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLAggregateExpr x) {
                if (x.getOver() != null) {
                    windows.add(x);
                }
                return true;
            }
        };
        for (SQLSelectItem si : items) {
            if (si != null && si.getExpr() != null) {
                si.getExpr().accept(collector);
            }
        }
        return windows;
    }

    private static Map<SQLAggregateExpr, Object[]> precomputeWindowFunctionsOnRows(List<SQLSelectItem> selectItems,
                                                                                   List<JoinedRow> rows) {
        List<SQLAggregateExpr> winExprs = collectWindowExpressions(selectItems);
        if (winExprs.isEmpty() || rows.isEmpty()) {
            return Collections.emptyMap();
        }
        return computeWindowValues(winExprs, rows.size(),
                (expr, idx) -> evalRowExpr(expr, rows.get(idx), Collections.emptyMap(), null));
    }

    private static Map<SQLAggregateExpr, Object[]> precomputeWindowFunctionsOnGroups(List<SQLSelectItem> selectItems,
                                                                                     List<List<JoinedRow>> groupBuckets) {
        List<SQLAggregateExpr> winExprs = collectWindowExpressions(selectItems);
        if (winExprs.isEmpty() || groupBuckets.isEmpty()) {
            return Collections.emptyMap();
        }
        return computeWindowValues(winExprs, groupBuckets.size(),
                (expr, idx) -> evalGroupExpr(expr, groupBuckets.get(idx), Collections.emptyMap(), null));
    }

    @FunctionalInterface
    private interface IndexedExprEvaluator {
        Object eval(SQLExpr expr, int rowIndex);
    }

    private static Map<SQLAggregateExpr, Object[]> computeWindowValues(List<SQLAggregateExpr> winExprs,
                                                                       int rowCount,
                                                                       IndexedExprEvaluator evaluator) {
        Map<SQLAggregateExpr, Object[]> result = new IdentityHashMap<>();
        for (SQLAggregateExpr w : winExprs) {
            SQLOver over = w.getOver();
            Object[] values = new Object[rowCount];

            // 1. PARTITION BY 分区
            Map<List<Object>, List<Integer>> partitions = new LinkedHashMap<>();
            List<SQLExpr> partExprs = over != null ? over.getPartitionBy() : Collections.emptyList();
            for (int i = 0; i < rowCount; i++) {
                List<Object> pKey = new ArrayList<>();
                if (partExprs != null) {
                    for (SQLExpr pe : partExprs) {
                        pKey.add(normalizeGroupKeyValue(evaluator.eval(pe, i)));
                    }
                }
                partitions.computeIfAbsent(pKey, k -> new ArrayList<>()).add(i);
            }

            // 2. 分区内 ORDER BY 排序与窗口计算
            SQLOrderBy winOrder = over != null ? over.getOrderBy() : null;
            List<SQLSelectOrderByItem> orderItems = (winOrder != null && winOrder.getItems() != null)
                    ? winOrder.getItems() : Collections.emptyList();
            boolean hasOrderBy = !orderItems.isEmpty();
            boolean isRowsFrame = over != null && over.getWindowingType() == SQLOver.WindowingType.ROWS;
            String fn = w.getMethodName() != null ? w.getMethodName().trim().toUpperCase(Locale.ROOT) : "";
            List<SQLExpr> args = w.getArguments();
            SQLExpr arg0 = (args != null && !args.isEmpty()) ? args.get(0) : null;

            for (List<Integer> partIndices : partitions.values()) {
                if (hasOrderBy) {
                    partIndices.sort((i1, i2) -> {
                        for (SQLSelectOrderByItem oi : orderItems) {
                            Object v1 = evaluator.eval(oi.getExpr(), i1);
                            Object v2 = evaluator.eval(oi.getExpr(), i2);
                            int cmp = compareSqlValues(v1, v2);
                            if (cmp != 0) {
                                return oi.getType() == SQLOrderingSpecification.DESC ? -cmp : cmp;
                            }
                        }
                        return Integer.compare(i1, i2);
                    });
                }

                // 预先计算每行的 ORDER BY peer-key 用于 RANK / DENSE_RANK / RANGE 帧
                List<List<Object>> peerKeys = null;
                if (hasOrderBy) {
                    peerKeys = new ArrayList<>(partIndices.size());
                    for (int rowIdx : partIndices) {
                        List<Object> pk = new ArrayList<>(orderItems.size());
                        for (SQLSelectOrderByItem oi : orderItems) {
                            pk.add(normalizeGroupKeyValue(evaluator.eval(oi.getExpr(), rowIdx)));
                        }
                        peerKeys.add(pk);
                    }
                }

                if ("ROW_NUMBER".equals(fn)) {
                    for (int pos = 0; pos < partIndices.size(); pos++) {
                        values[partIndices.get(pos)] = (long) (pos + 1);
                    }
                } else if ("RANK".equals(fn)) {
                    long rank = 1L;
                    for (int pos = 0; pos < partIndices.size(); pos++) {
                        if (pos > 0 && (peerKeys == null || !peerKeys.get(pos).equals(peerKeys.get(pos - 1)))) {
                            rank = pos + 1L;
                        }
                        values[partIndices.get(pos)] = rank;
                    }
                } else if ("DENSE_RANK".equals(fn)) {
                    long denseRank = 1L;
                    for (int pos = 0; pos < partIndices.size(); pos++) {
                        if (pos > 0 && (peerKeys == null || !peerKeys.get(pos).equals(peerKeys.get(pos - 1)))) {
                            denseRank++;
                        }
                        values[partIndices.get(pos)] = denseRank;
                    }
                } else if ("SUM".equals(fn) || "AVG".equals(fn) || "COUNT".equals(fn) || "MIN".equals(fn) || "MAX".equals(fn)) {
                    List<Object> evaluatedArgs = new ArrayList<>(partIndices.size());
                    for (int rowIdx : partIndices) {
                        if ("COUNT".equals(fn) && (arg0 == null || arg0 instanceof SQLAllColumnExpr)) {
                            evaluatedArgs.add(1L);
                        } else {
                            evaluatedArgs.add(evaluator.eval(arg0, rowIdx));
                        }
                    }

                    if (!hasOrderBy) {
                        // 无 ORDER BY：整分区全量聚合
                        Object aggVal = computeWindowAggregateSlice(fn, evaluatedArgs, 0, evaluatedArgs.size());
                        for (int rowIdx : partIndices) {
                            values[rowIdx] = aggVal;
                        }
                    } else if (isRowsFrame) {
                        // ROWS UNBOUNDED PRECEDING TO CURRENT ROW
                        for (int pos = 0; pos < partIndices.size(); pos++) {
                            values[partIndices.get(pos)] = computeWindowAggregateSlice(fn, evaluatedArgs, 0, pos + 1);
                        }
                    } else {
                        // SQL 标准默认 RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW（同序同行共享累加值）
                        int pos = 0;
                        while (pos < partIndices.size()) {
                            int peerEnd = pos + 1;
                            while (peerEnd < partIndices.size() && peerKeys.get(peerEnd).equals(peerKeys.get(pos))) {
                                peerEnd++;
                            }
                            Object runningVal = computeWindowAggregateSlice(fn, evaluatedArgs, 0, peerEnd);
                            for (int k = pos; k < peerEnd; k++) {
                                values[partIndices.get(k)] = runningVal;
                            }
                            pos = peerEnd;
                        }
                    }
                } else {
                    throw new BusinessException("A0400", "联邦执行引擎暂不支持窗口函数：" + fn);
                }
            }
            result.put(w, values);
        }
        return result;
    }

    private static Object computeWindowAggregateSlice(String fn, List<Object> allArgs, int fromIdx, int toExclusive) {
        if ("COUNT".equals(fn)) {
            long cnt = 0L;
            for (int i = fromIdx; i < toExclusive; i++) {
                if (allArgs.get(i) != null) cnt++;
            }
            return cnt;
        }
        List<Object> nonNulls = new ArrayList<>();
        for (int i = fromIdx; i < toExclusive; i++) {
            Object v = allArgs.get(i);
            if (v != null) nonNulls.add(v);
        }
        if (nonNulls.isEmpty()) return null;
        return switch (fn) {
            case "SUM" -> {
                BigDecimal sum = BigDecimal.ZERO;
                for (Object v : nonNulls) {
                    BigDecimal bd = tryToBigDecimal(v);
                    if (bd != null) sum = sum.add(bd);
                }
                yield normalizeNumericResult(sum);
            }
            case "AVG" -> {
                BigDecimal sum = BigDecimal.ZERO;
                int cnt = 0;
                for (Object v : nonNulls) {
                    BigDecimal bd = tryToBigDecimal(v);
                    if (bd != null) {
                        sum = sum.add(bd);
                        cnt++;
                    }
                }
                yield cnt == 0 ? null : normalizeNumericResult(sum.divide(BigDecimal.valueOf(cnt), 4, RoundingMode.HALF_UP));
            }
            case "MIN" -> {
                Object min = nonNulls.get(0);
                for (int i = 1; i < nonNulls.size(); i++) {
                    if (compareSqlValues(nonNulls.get(i), min) < 0) min = nonNulls.get(i);
                }
                yield min;
            }
            case "MAX" -> {
                Object max = nonNulls.get(0);
                for (int i = 1; i < nonNulls.size(); i++) {
                    if (compareSqlValues(nonNulls.get(i), max) > 0) max = nonNulls.get(i);
                }
                yield max;
            }
            default -> null;
        };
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

        if (source instanceof SQLSubqueryTableSource sub && sub.getSelect() != null) {
            QueryEvalOutput subOut = executeSelectQuery(
                    sub.getSelect().getQuery(),
                    normTables,
                    MAX_JOIN_INTERMEDIATE_ROWS,
                    sub.getSelect().getOrderBy(),
                    sub.getSelect().getLimit());
            String effectiveAlias = (sub.getAlias() != null && !sub.getAlias().isBlank())
                    ? stripIdentQuotes(sub.getAlias()).toLowerCase(Locale.ROOT)
                    : "__subquery__";
            List<JoinedRow> rows = new ArrayList<>(subOut.rows().size());
            for (Map<String, Object> r : subOut.rows()) {
                rows.add(JoinedRow.single(effectiveAlias, r));
            }
            LinkedHashMap<String, List<String>> schema = new LinkedHashMap<>();
            schema.put(effectiveAlias, subOut.columns());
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
                if (x.getOver() != null) {
                    // 窗口函数不触发 GROUP BY 折叠，仅继续检查其内层是否嵌套聚合函数（如 SUM(SUM(a)) OVER (...)）
                    if (x.getArguments() != null) {
                        for (SQLExpr arg : x.getArguments()) {
                            if (arg != null) arg.accept(this);
                        }
                    }
                    return false;
                }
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
        return evalGroupExpr(expr, groupRows, aliasValues, null);
    }

    private static Object evalGroupExpr(SQLExpr expr, List<JoinedRow> groupRows,
                                        Map<String, Object> aliasValues, WindowEvalContext winCtx) {
        if (expr == null) return null;
        if (expr instanceof SQLAggregateExpr agg) {
            if (agg.getOver() != null && winCtx != null) {
                return winCtx.lookup(agg);
            }
            return evalAggregate(agg, groupRows);
        }
        if (expr instanceof SQLBinaryOpExpr bin) {
            return evalBinaryOp(bin.getOperator(),
                    evalGroupExpr(bin.getLeft(), groupRows, aliasValues, winCtx),
                    evalGroupExpr(bin.getRight(), groupRows, aliasValues, winCtx));
        }
        if (expr instanceof SQLNotExpr notExpr) {
            return !isTruthy(evalGroupExpr(notExpr.getExpr(), groupRows, aliasValues, winCtx));
        }
        if (expr instanceof SQLMethodInvokeExpr fn) {
            List<Object> args = new ArrayList<>();
            if (fn.getArguments() != null) {
                for (SQLExpr a : fn.getArguments()) {
                    args.add(evalGroupExpr(a, groupRows, aliasValues, winCtx));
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
        return evalRowExpr(expr, sample, aliasValues, winCtx);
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
        return evalRowExpr(expr, row, aliasValues, null);
    }

    private static Object evalRowExpr(SQLExpr expr, JoinedRow row, Map<String, Object> aliasValues, WindowEvalContext winCtx) {
        if (expr == null || expr instanceof SQLNullExpr) return null;
        if (expr instanceof SQLAggregateExpr agg && agg.getOver() != null && winCtx != null) {
            return winCtx.lookup(agg);
        }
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
            return !isTruthy(evalRowExpr(notExpr.getExpr(), row, aliasValues, winCtx));
        }
        if (expr instanceof SQLUnaryExpr unary) {
            Object val = evalRowExpr(unary.getExpr(), row, aliasValues, winCtx);
            if (unary.getOperator() == SQLUnaryOperator.Not) return !isTruthy(val);
            BigDecimal bd = tryToBigDecimal(val);
            if (bd != null && unary.getOperator() == SQLUnaryOperator.Negative) {
                return normalizeNumericResult(bd.negate());
            }
            return val;
        }
        if (expr instanceof SQLBetweenExpr between) {
            Object test = evalRowExpr(between.getTestExpr(), row, aliasValues, winCtx);
            Object begin = evalRowExpr(between.getBeginExpr(), row, aliasValues, winCtx);
            Object end = evalRowExpr(between.getEndExpr(), row, aliasValues, winCtx);
            if (test == null || begin == null || end == null) return false;
            boolean inRange = compareSqlValues(test, begin) >= 0 && compareSqlValues(test, end) <= 0;
            return between.isNot() ? !inRange : inRange;
        }
        if (expr instanceof SQLInListExpr inList) {
            Object target = evalRowExpr(inList.getExpr(), row, aliasValues, winCtx);
            if (target == null) return false;
            boolean matched = false;
            for (SQLExpr item : inList.getTargetList()) {
                Object candidate = evalRowExpr(item, row, aliasValues, winCtx);
                if (candidate != null && compareSqlValues(target, candidate) == 0) {
                    matched = true;
                    break;
                }
            }
            return inList.isNot() ? !matched : matched;
        }
        if (expr instanceof SQLCaseExpr caseExpr) {
            Object base = caseExpr.getValueExpr() != null ? evalRowExpr(caseExpr.getValueExpr(), row, aliasValues, winCtx) : null;
            for (SQLCaseExpr.Item it : caseExpr.getItems()) {
                boolean hit = caseExpr.getValueExpr() != null
                        ? (base != null && compareSqlValues(base, evalRowExpr(it.getConditionExpr(), row, aliasValues, winCtx)) == 0)
                        : isTruthy(evalRowExpr(it.getConditionExpr(), row, aliasValues, winCtx));
                if (hit) {
                    return evalRowExpr(it.getValueExpr(), row, aliasValues, winCtx);
                }
            }
            return caseExpr.getElseExpr() != null ? evalRowExpr(caseExpr.getElseExpr(), row, aliasValues, winCtx) : null;
        }
        if (expr instanceof SQLBinaryOpExpr bin) {
            SQLBinaryOperator op = bin.getOperator();
            if (op == SQLBinaryOperator.BooleanAnd) {
                return isTruthy(evalRowExpr(bin.getLeft(), row, aliasValues, winCtx))
                        && isTruthy(evalRowExpr(bin.getRight(), row, aliasValues, winCtx));
            }
            if (op == SQLBinaryOperator.BooleanOr) {
                return isTruthy(evalRowExpr(bin.getLeft(), row, aliasValues, winCtx))
                        || isTruthy(evalRowExpr(bin.getRight(), row, aliasValues, winCtx));
            }
            Object l = evalRowExpr(bin.getLeft(), row, aliasValues, winCtx);
            Object r = evalRowExpr(bin.getRight(), row, aliasValues, winCtx);
            return evalBinaryOp(op, l, r);
        }
        if (expr instanceof SQLMethodInvokeExpr fn) {
            List<Object> args = new ArrayList<>();
            if (fn.getArguments() != null) {
                for (SQLExpr a : fn.getArguments()) {
                    args.add(evalRowExpr(a, row, aliasValues, winCtx));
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
    // Flagship #8 — 存储空间树图（Treemap）、碎片膨胀与零命中/冗余索引治理顾问
    // =========================================================================

    public record TableStorageMetric(String dbName,
                                     String tableName,
                                     String engine,
                                     long tableRows,
                                     long dataBytes,
                                     long indexBytes,
                                     long freeBytes,
                                     long liveTuples,
                                     long deadTuples,
                                     Date createTime) {
    }

    public record IndexUsageMetric(String dbName,
                                   String tableName,
                                   String indexName,
                                   long scanCount,
                                   long readCount,
                                   long writeCount,
                                   long indexSizeBytes,
                                   boolean primaryOrUnique) {
    }

    public record IndexDefinitionMeta(String dbName,
                                      String tableName,
                                      String indexName,
                                      boolean unique,
                                      boolean primary,
                                      List<String> columns) {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StorageSlimTarget {
        private String dbName;
        private String tableName;
        private String indexName;
        /** DROP_INDEX | OPTIMIZE_TABLE | PG_REPACK */
        private String action;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StorageSlimTicketRequest {
        private Long instanceId;
        private String dbName;
        /** DROP_INDEX | OPTIMIZE_TABLE | PG_REPACK | BATCH_SLIM */
        private String actionType;
        private List<StorageSlimTarget> targets;
        private String reason;
        private Boolean autoSubmit;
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
        String filterDb = validateOptionalIdentifier(dbName, "数据库名");
        String password = dbInstanceService.resolvePassword(instance);
        String jdbcUrl = filterDb.isEmpty()
                ? instance.getJdbcUrl()
                : JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), filterDb);

        List<TableStorageMetric> tableMetrics = new ArrayList<>();
        List<IndexUsageMetric> indexUsages = new ArrayList<>();
        List<IndexDefinitionMeta> indexDefs = new ArrayList<>();
        String probeStatus = "LIVE_PROBED";
        String probeMessage = "已实时采集目标实例表空间、膨胀碎片率及索引使用统计";

        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            try { conn.setReadOnly(true); } catch (Exception ignored) {}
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
    public static Map<String, Object> analyzeStorageBloatAndIndexes(String dbType,
                                                                    List<TableStorageMetric> tables,
                                                                    List<IndexUsageMetric> indexUsages,
                                                                    List<IndexDefinitionMeta> indexDefs) {
        SqlDialect dialect = toSqlDialect(dbType);
        boolean isPg = dialect == SqlDialect.POSTGRES;
        List<TableStorageMetric> safeTables = tables != null ? tables : Collections.emptyList();
        List<IndexUsageMetric> safeUsages = indexUsages != null ? indexUsages : Collections.emptyList();
        List<IndexDefinitionMeta> safeDefs = indexDefs != null ? indexDefs : Collections.emptyList();

        long totalDataBytes = 0L;
        long totalIndexBytes = 0L;
        long totalReclaimableBytes = 0L;
        long oldestCreateMs = Long.MAX_VALUE;

        Map<String, List<Map<String, Object>>> dbTableNodes = new LinkedHashMap<>();
        Map<String, double[]> dbTotals = new LinkedHashMap<>(); // [dataMb, indexMb, reclaimableMb, totalMb]
        List<Map<String, Object>> bloatedTables = new ArrayList<>();

        for (TableStorageMetric tm : safeTables) {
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
                String ddl = SAFE_IDENTIFIER.matcher(tbl).matches() && SAFE_IDENTIFIER.matcher(db).matches()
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
        for (IndexUsageMetric um : safeUsages) {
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
                    Instant.ofEpochMilli(oldestCreateMs).atZone(java.time.ZoneOffset.UTC).toLocalDate(),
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

    private static List<Map<String, Object>> detectRedundantLeftPrefixIndexes(List<IndexDefinitionMeta> defs, SqlDialect dialect) {
        Map<String, List<IndexDefinitionMeta>> byTable = new LinkedHashMap<>();
        for (IndexDefinitionMeta d : defs) {
            if (d == null || d.columns() == null || d.columns().isEmpty()) continue;
            String key = (safeString(d.dbName()) + "." + safeString(d.tableName())).toLowerCase(Locale.ROOT);
            byTable.computeIfAbsent(key, k -> new ArrayList<>()).add(d);
        }

        List<Map<String, Object>> redundant = new ArrayList<>();
        for (List<IndexDefinitionMeta> tableIndexes : byTable.values()) {
            Set<String> alreadyFlagged = new HashSet<>();
            for (int i = 0; i < tableIndexes.size(); i++) {
                IndexDefinitionMeta a = tableIndexes.get(i);
                if (a.primary() || "PRIMARY".equalsIgnoreCase(a.indexName())) continue;
                String aKey = a.indexName().toLowerCase(Locale.ROOT);
                if (alreadyFlagged.contains(aKey)) continue;

                for (int j = 0; j < tableIndexes.size(); j++) {
                    if (i == j) continue;
                    IndexDefinitionMeta b = tableIndexes.get(j);
                    if (b.columns().size() < a.columns().size()) continue;
                    // 若 A 是唯一索引但 B 非唯一或列数更长，不可将 A 判为冗余（唯一约束语义不可替代）
                    if (a.unique() && (!b.unique() || b.columns().size() > a.columns().size())) {
                        continue;
                    }
                    // 完全同列重名去重规则：保留主键/唯一索引或字典序较小的索引，仅标记后者为冗余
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
                || !SAFE_IDENTIFIER.matcher(tableName).matches()
                || !SAFE_IDENTIFIER.matcher(indexName).matches()) {
            return "";
        }
        String safeDb = (dbName != null && SAFE_IDENTIFIER.matcher(dbName).matches()) ? dbName : "";
        if (dialect == SqlDialect.POSTGRES) {
            String qualifiedIdx = safeDb.isEmpty() ? quoteIdent(indexName, dialect) : (quoteIdent(safeDb, dialect) + "." + quoteIdent(indexName, dialect));
            return "DROP INDEX CONCURRENTLY IF EXISTS " + qualifiedIdx + ";";
        }
        return "ALTER TABLE " + qualifyTable(safeDb, tableName, dialect) + " DROP INDEX "
                + quoteIdent(indexName, dialect) + ", ALGORITHM=INPLACE, LOCK=NONE;";
    }

    /**
     * 一键将零命中/冗余索引清理、OPTIMIZE TABLE 或 pg_repack 瘦身方案生成标准审批工单（或预填载荷）。
     */
    public Map<String, Object> createStorageSlimTicket(SysUser user, StorageSlimTicketRequest req) {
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
        String defaultDb = validateOptionalIdentifier(req.getDbName(), "数据库名");
        if (defaultDb.isEmpty() && instance.getDatabaseName() != null) {
            defaultDb = validateOptionalIdentifier(instance.getDatabaseName(), "数据库名");
        }

        String defaultAction = (req.getActionType() != null && !req.getActionType().isBlank())
                ? req.getActionType().trim().toUpperCase(Locale.ROOT)
                : "DROP_INDEX";

        List<String> ddlLines = new ArrayList<>();
        List<List<String>> pgRepackCommands = new ArrayList<>();
        OnlineDdlExecutorService repackHelper = new OnlineDdlExecutorService();

        for (StorageSlimTarget target : req.getTargets()) {
            if (target == null) continue;
            String tDb = (target.getDbName() != null && !target.getDbName().isBlank())
                    ? validateIdentifier(target.getDbName(), "数据库名")
                    : defaultDb;
            String tTable = validateIdentifier(target.getTableName(), "表名");
            String action = (target.getAction() != null && !target.getAction().isBlank())
                    ? target.getAction().trim().toUpperCase(Locale.ROOT)
                    : defaultAction;

            if ("DROP_INDEX".equals(action)) {
                String idx = validateIdentifier(target.getIndexName(), "索引名");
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

    private void collectMysqlStorageAndIndexMetrics(Connection conn,
                                                    String filterDb,
                                                    List<TableStorageMetric> tableMetrics,
                                                    List<IndexUsageMetric> indexUsages,
                                                    List<IndexDefinitionMeta> indexDefs) throws Exception {
        // 1. information_schema.TABLES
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
                    tableMetrics.add(new TableStorageMetric(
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

        // 2. information_schema.STATISTICS -> 索引结构与唯一性
        String statSql = "SELECT TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, NON_UNIQUE, COLUMN_NAME "
                + "FROM information_schema.STATISTICS WHERE "
                + (filterDb.isEmpty()
                ? "TABLE_SCHEMA NOT IN ('mysql','information_schema','performance_schema','sys') "
                : "TABLE_SCHEMA = ? ")
                + "ORDER BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX";
        Map<String, List<String>> idxColsMap = new LinkedHashMap<>();
        Map<String, boolean[]> idxFlagsMap = new LinkedHashMap<>(); // [unique, primary]
        Map<String, String[]> idxHeaderMap = new LinkedHashMap<>(); // [db, table, index]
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
            indexDefs.add(new IndexDefinitionMeta(hdr[0], hdr[1], hdr[2], flags[0], flags[1], e.getValue()));
        }

        // 3. performance_schema.table_io_waits_summary_by_index_usage -> 0-hit 未使用索引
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
                    indexUsages.add(new IndexUsageMetric(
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

    private void collectPostgresStorageAndIndexMetrics(Connection conn,
                                                       String filterSchema,
                                                       List<TableStorageMetric> tableMetrics,
                                                       List<IndexUsageMetric> indexUsages,
                                                       List<IndexDefinitionMeta> indexDefs) throws Exception {
        // 1. pg_stat_user_tables + pg_relation_size / pg_indexes_size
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
                    tableMetrics.add(new TableStorageMetric(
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

        // 2. pg_stat_user_indexes -> idx_scan = 0 零命中索引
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
                    indexUsages.add(new IndexUsageMetric(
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

        // 3. pg_index + pg_attribute 索引列定义（用于左前缀冗余检测）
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
                    indexDefs.add(new IndexDefinitionMeta(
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

    private static double bytesToMb(long bytes) {
        return round2(Math.max(0L, bytes) / (1024.0d * 1024.0d));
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
