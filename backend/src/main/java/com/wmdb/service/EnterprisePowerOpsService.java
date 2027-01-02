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
import java.time.Duration;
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
    private static final Pattern SAFE_BINLOG_FILE = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final Pattern SAFE_TIMESTAMP = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,6})?$");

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
    private StorageBloatAdvisorService storageBloatAdvisorService;
    private HaClusterCoordinatorService haClusterCoordinatorService;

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

    @Autowired(required = false)
    public void setStorageBloatAdvisorService(StorageBloatAdvisorService storageBloatAdvisorService) {
        this.storageBloatAdvisorService = storageBloatAdvisorService;
    }

    @Autowired(required = false)
    public void setHaClusterCoordinatorService(HaClusterCoordinatorService haClusterCoordinatorService) {
        this.haClusterCoordinatorService = haClusterCoordinatorService;
    }

    private StorageBloatAdvisorService resolveStorageBloatAdvisor() {
        return storageBloatAdvisorService != null
                ? storageBloatAdvisorService
                : new StorageBloatAdvisorService(dbInstanceService, targetDataSourceManager, ticketService);
    }

    public Map<String, Object> getHaClusterStatus() {
        return haClusterCoordinatorService != null
                ? haClusterCoordinatorService.getClusterStatus()
                : new HaClusterCoordinatorService(null).getClusterStatus();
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
        /** 强制通过原生二进制 COM_BINLOG_DUMP 协议实时解码 ROW 行镜像 */
        private Boolean useBinaryDumpProtocol;
        /** 可选离线二进制 Binlog Base64 字节块（直接协议帧解码） */
        private String binaryBinlogBase64;
        /** 二进制流拉取超时毫秒上限（默认 6000ms） */
        private Integer binaryDumpTimeoutMs;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RowBinlogDecodeRequest {
        private Long instanceId;
        private String dbName;
        private String tableName;
        private String dialect;
        /** 离线二进制 .bin 或原始事件帧 Base64 编码 */
        private String binlogBase64;
        /** 启用直连 COM_BINLOG_DUMP 协议流式解码 */
        private Boolean useBinaryDumpProtocol;
        private String binlogFile;
        private Long startPosition;
        private Long endPosition;
        private Integer maxEvents;
        private Integer timeoutMs;
        private List<String> columnNames;
        private List<String> primaryKeyColumns;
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
     * 纯函数解析 MySQL ROW 格式 Binlog 文本并生成逆向补偿 Undo SQL（委托 {@link MysqlBinaryLogPacketDecoder}）
     */
    public static Map<String, Object> parseRowBinlogToUndo(String binlogText,
                                                           String defaultDb,
                                                           String defaultTable,
                                                           List<String> overrideColumnNames,
                                                           String dialectName) {
        return MysqlBinaryLogPacketDecoder.parseRowBinlogToUndo(
                binlogText, defaultDb, defaultTable, overrideColumnNames, dialectName);
    }

    /**
     * 解码二进制 MySQL ROW 格式 Binlog（支持离线 Base64 二进制块或直连 COM_BINLOG_DUMP 协议）并生成 LIFO 逆向 Undo SQL。
     */
    public Map<String, Object> decodeRowBinlog(SysUser user, RowBinlogDecodeRequest req) {
        if (req == null) {
            throw new BusinessException("A0400", "二进制 ROW Binlog 解码请求参数不能为空");
        }
        DbInstance instance = req.getInstanceId() != null
                ? dbInstanceService.requireInstanceAccess(req.getInstanceId(), user)
                : null;
        String dialect = (req.getDialect() != null && !req.getDialect().isBlank())
                ? req.getDialect().trim().toLowerCase(Locale.ROOT)
                : (instance != null ? JdbcUrlSecurityValidator.validateDbType(instance.getDbType()) : "mysql");
        String dbName = validateOptionalIdentifier(req.getDbName(), "数据库名");
        if (dbName.isEmpty() && instance != null && instance.getDatabaseName() != null) {
            dbName = validateOptionalIdentifier(instance.getDatabaseName(), "数据库名");
        }
        String tableName = validateOptionalIdentifier(req.getTableName(), "表名");
        List<String> colNames = req.getColumnNames();
        if ((colNames == null || colNames.isEmpty()) && instance != null && !dbName.isEmpty() && !tableName.isEmpty()) {
            colNames = tryFetchTableColumnNames(instance, dbName, tableName);
        }

        MysqlBinaryLogPacketDecoder.BinlogDecodeResult decoded;
        String mode;
        if (req.getBinlogBase64() != null && !req.getBinlogBase64().isBlank()) {
            decoded = MysqlBinaryLogPacketDecoder.decodeBinlogBase64(req.getBinlogBase64(), dbName, tableName, colNames);
            mode = "BINARY_ROW_BASE64";
        } else if (Boolean.TRUE.equals(req.getUseBinaryDumpProtocol()) && instance != null) {
            String targetFile = req.getBinlogFile() != null ? req.getBinlogFile().trim() : "";
            if (targetFile.isEmpty() || !SAFE_BINLOG_FILE.matcher(targetFile).matches()) {
                throw new BusinessException("A0400", "直连 COM_BINLOG_DUMP 模式必须提供合法的 Binlog 文件名");
            }
            MysqlBinaryLogPacketDecoder.HostPort hp = MysqlBinaryLogPacketDecoder.resolveMysqlHostPort(
                    instance.getHost(), instance.getPort(), instance.getJdbcUrl());
            String password = dbInstanceService.resolvePassword(instance);
            long startPos = req.getStartPosition() != null && req.getStartPosition() >= 4L ? req.getStartPosition() : 4L;
            int maxEvents = req.getMaxEvents() != null ? req.getMaxEvents() : 300;
            int timeoutMs = req.getTimeoutMs() != null ? req.getTimeoutMs() : 6000;
            decoded = MysqlBinaryLogPacketDecoder.streamBinlogDumpPackets(
                    hp.host(), hp.port(), instance.getUsername(), password,
                    targetFile, startPos, req.getEndPosition(), maxEvents, timeoutMs, dbName, tableName, colNames);
            mode = "LIVE_COM_BINLOG_DUMP";
        } else {
            throw new BusinessException("A0400", "请提供二进制 Binlog Base64 数据块，或指定实例并启用 useBinaryDumpProtocol=true");
        }

        Map<String, Object> result = MysqlBinaryLogPacketDecoder.buildUndoFromDecodedRows(
                decoded, dbName, tableName, colNames, req.getPrimaryKeyColumns(), dialect);
        result.put("mode", mode);
        result.put("instanceId", instance != null ? instance.getId() : null);
        result.put("binaryProtocolUsed", true);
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
        return MysqlBinaryLogPacketDecoder.extractMysqlLiveBinlog(
                targetDataSourceManager, instance, password, dialect, dbName, tableName, req, limit);
    }

    /**
     * 纯函数解析 SHOW BINLOG EVENTS 实时事件流（委托 {@link MysqlBinaryLogPacketDecoder}）。
     */
    public static Map<String, Object> parseLiveMysqlBinlogEvents(List<LiveBinlogEventRow> events,
                                                                 String filterDb,
                                                                 String filterTable,
                                                                 List<String> boundColumns,
                                                                 List<String> pkCols,
                                                                 String dialectName) {
        return MysqlBinaryLogPacketDecoder.parseLiveMysqlBinlogEvents(
                events, filterDb, filterTable, boundColumns, pkCols, dialectName);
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
        return EnterprisePowerOpsSupport.parsePostgresLogicalChanges(
                records, filterSchema, filterTable, decoderFormat, pkCols);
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

    private static String buildUndoInsertSql(String qualifiedTable, Map<String, Object> beforeCols, SqlDialect dialect) {
        return MysqlBinaryLogPacketDecoder.buildUndoInsertSql(qualifiedTable, beforeCols, dialect);
    }

    private static String buildUndoUpdateSql(String qualifiedTable,
                                             Map<String, Object> beforeCols,
                                             Map<String, Object> afterCols,
                                             List<String> pkCols,
                                             SqlDialect dialect) {
        return MysqlBinaryLogPacketDecoder.buildUndoUpdateSql(qualifiedTable, beforeCols, afterCols, pkCols, dialect);
    }

    private static String buildUndoDeleteSql(String qualifiedTable,
                                             Map<String, Object> afterCols,
                                             List<String> pkCols,
                                             SqlDialect dialect) {
        return MysqlBinaryLogPacketDecoder.buildUndoDeleteSql(qualifiedTable, afterCols, pkCols, dialect);
    }

    private static LinkedHashMap<String, Object> sanitizeRowKeys(Map<String, Object> row) {
        return MysqlBinaryLogPacketDecoder.sanitizeRowKeys(row);
    }

    private static Map<String, Object> buildDiffItem(int idx, String op, String db, String tbl,
                                                     Map<String, Object> before, Map<String, Object> after,
                                                     List<String> changed, String undoSql) {
        return MysqlBinaryLogPacketDecoder.buildDiffItem(idx, op, db, tbl, before, after, changed, undoSql);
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
        return EnterprisePowerOpsSupport.isValidLuhn(raw);
    }

    /**
     * 中国大陆 18 位居民身份证号校验（含 GB 11643-1999 校验位）
     */
    public static boolean isValidChinaIdCard(String raw) {
        return EnterprisePowerOpsSupport.isValidChinaIdCard(raw);
    }

    /**
     * 纯函数综合字段名/注释语义 + 样本值正则/Luhn/身份证校验识别敏感分类与 L1~L4 等级
     */
    public static SensitiveClassification classifySensitiveColumn(String columnName,
                                                                  String dataType,
                                                                  String columnComment,
                                                                  List<String> samples) {
        return EnterprisePowerOpsSupport.classifySensitiveColumn(columnName, dataType, columnComment, samples);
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
        String granularity = EnterprisePowerOpsSupport.normalizeGranularity(req.getGranularity());
        int advanceCount = req.getAdvanceCount() != null ? Math.max(1, Math.min(req.getAdvanceCount(), 36)) : 3;
        int retentionCount = req.getRetentionCount() != null ? Math.max(1, Math.min(req.getRetentionCount(), 365)) : 12;
        int dropExpired = EnterprisePowerOpsSupport.toIntFlag(req.getDropExpired(), 0);
        int enabled = EnterprisePowerOpsSupport.toIntFlag(req.getEnabled(), 1);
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
     * 每日凌晨 02:15 自动巡检并执行已启用的分区表预建与过期清理策略（多副本 HA 分布式互斥锁保护）
     */
    @Scheduled(cron = "0 15 2 * * ?")
    public void scheduledPartitionLifecycleMaintenance() {
        if (haClusterCoordinatorService != null) {
            boolean ran = haClusterCoordinatorService.tryRunWithClusterLock(
                    "scheduled:partition-lifecycle-maintenance",
                    Duration.ofMinutes(20),
                    this::runScheduledPartitionLifecycleMaintenanceInternal);
            if (!ran) {
                log.debug("[EnterprisePowerOps] 其他副本正在执行分区生命周期定时巡检，本节点跳过本次触发");
            }
            return;
        }
        runScheduledPartitionLifecycleMaintenanceInternal();
    }

    private void runScheduledPartitionLifecycleMaintenanceInternal() {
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
        return EnterprisePowerOpsSupport.planPartitionMaintenance(
                dbType, dbName, tableName, partitionColumn, granularity,
                advanceCount, retentionCount, dropExpired, existingPartitions, referenceDate);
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
        return EnterprisePowerOpsSupport.computeDataProfile(columns, rows, sourceLabel);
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
        return EnterprisePowerOpsSupport.buildBlockingTree(edges, sessionMap);
    }

    /**
     * 纯函数解析 MySQL SHOW ENGINE INNODB STATUS 中的 LATEST DETECTED DEADLOCK 死锁环路
     */
    public static List<Map<String, Object>> parseInnoDbDeadlockSection(String innodbStatusText) {
        return EnterprisePowerOpsSupport.parseInnoDbDeadlockSection(innodbStatusText);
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
        String src = EnterprisePowerOpsSupport.normalizeMigrationDialect(req.getSourceDialect(), "mysql");
        String tgt = EnterprisePowerOpsSupport.normalizeMigrationDialect(req.getTargetDialect(), "postgresql");
        String sqlText = (req.getSqlBatch() != null && !req.getSqlBatch().isBlank())
                ? req.getSqlBatch()
                : req.getSqlOrDdlBatch();

        String sourceMode = "DIRECT_SQL";
        if ((sqlText == null || sqlText.isBlank()) && req.getInstanceId() != null) {
            DbInstance instance = dbInstanceService.requireInstanceAccess(req.getInstanceId(), user);
            if (req.getSourceDialect() == null || req.getSourceDialect().isBlank()) {
                src = EnterprisePowerOpsSupport.normalizeMigrationDialect(instance.getDbType(), "mysql");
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
        return EnterprisePowerOpsSupport.assessMigrationCompatibility(sourceDialect, targetDialect, sqlBatch);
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
     * 实时探测目标实例库表存储空间 Treemap、碎片膨胀率、90 天容量增长预测、零命中索引与左前缀冗余索引清单（委托 {@link StorageBloatAdvisorService}）。
     */
    public Map<String, Object> analyzeStorageBloat(SysUser user, Long instanceId, String dbName) {
        return resolveStorageBloatAdvisor().analyzeStorageBloat(user, instanceId, dbName);
    }

    /**
     * 纯函数计算存储空间 Treemap 层级、碎片/死元组膨胀排行、90 天增长预测、零命中索引与左前缀冗余索引清单（委托 {@link StorageBloatAdvisorService}）。
     */
    public static Map<String, Object> analyzeStorageBloatAndIndexes(String dbType,
                                                                    List<TableStorageMetric> tables,
                                                                    List<IndexUsageMetric> indexUsages,
                                                                    List<IndexDefinitionMeta> indexDefs) {
        return StorageBloatAdvisorService.analyzeStorageBloatAndIndexes(dbType, tables, indexUsages, indexDefs);
    }

    /**
     * 一键将零命中/冗余索引清理、OPTIMIZE TABLE 或 pg_repack 瘦身方案生成标准审批工单（委托 {@link StorageBloatAdvisorService}）。
     */
    public Map<String, Object> createStorageSlimTicket(SysUser user, StorageSlimTicketRequest req) {
        return resolveStorageBloatAdvisor().createStorageSlimTicket(user, req);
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
