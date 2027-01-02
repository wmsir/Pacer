package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLName;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.statement.*;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlAlterTableChangeColumn;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlAlterTableModifyColumn;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.rollback.SqlLiteral;
import com.wmdb.schemacompare.SchemaDiff;
import com.wmdb.schemacompare.SchemaDiffer;
import com.wmdb.schemacompare.SchemaLoader;
import com.wmdb.schemacompare.SchemaModel;
import com.wmdb.schemacompare.SyncDdlGenerator;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.OutboundUrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.time.Clock;
import java.util.*;
import java.util.Date;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * V16 新一代企业级数据治理与数据服务聚合核心服务（6 大核心平台能力）
 * <ol>
 *   <li>字段级数据血缘解析与变更爆炸半径评估（Column-Level Lineage &amp; Blast Radius）</li>
 *   <li>低代码受控脱敏数据服务 API（PreparedStatement 参数绑定、Scope Token、QPS 限流、TTL 缓存、IP CIDR 白名单与 OpenAPI 3.0）</li>
 *   <li>数据库内核参数实时采集、跨实例对比与 CIS 安全/高并发基线体检</li>
 *   <li>SQL 数据质量断言与变更后业务不变量校验套件</li>
 *   <li>外键闭包保持参照完整性的确定性 HMAC 一致脱敏子集导出</li>
 *   <li>多人实时协作排障查询房间 &amp; 移动端锁屏离线推送网关</li>
 * </ol>
 */
@Slf4j
@Service
public class NextGenGovernanceService {

    public static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");
    public static final Pattern SAFE_SLUG = Pattern.compile("^[a-z0-9][a-z0-9_-]{1,120}$");
    public static final Pattern SAFE_ROOM_CODE = Pattern.compile("^[A-Za-z0-9_-]{4,64}$");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("^-?\\d+(?:\\.\\d+)?$");
    private static final Pattern ALTER_DROP_COL_RE = Pattern.compile(
            "(?i)ALTER\\s+TABLE\\s+[`\"]?(?:([A-Za-z0-9_$]+)\\.)?([A-Za-z0-9_$]+)[`\"]?\\s+DROP\\s+(?:COLUMN\\s+)?(?:IF\\s+EXISTS\\s+)?[`\"]?([A-Za-z0-9_$]+)[`\"]?");
    private static final Pattern ALTER_MODIFY_COL_RE = Pattern.compile(
            "(?i)ALTER\\s+TABLE\\s+[`\"]?(?:([A-Za-z0-9_$]+)\\.)?([A-Za-z0-9_$]+)[`\"]?\\s+(?:MODIFY|ALTER)\\s+(?:COLUMN\\s+)?[`\"]?([A-Za-z0-9_$]+)[`\"]?");
    private static final Pattern ALTER_CHANGE_COL_RE = Pattern.compile(
            "(?i)ALTER\\s+TABLE\\s+[`\"]?(?:([A-Za-z0-9_$]+)\\.)?([A-Za-z0-9_$]+)[`\"]?\\s+(?:CHANGE|RENAME)\\s+(?:COLUMN\\s+)?[`\"]?([A-Za-z0-9_$]+)[`\"]?\\s+(?:TO\\s+)?[`\"]?([A-Za-z0-9_$]+)[`\"]?");
    private static final Pattern DROP_TABLE_RE = Pattern.compile(
            "(?i)DROP\\s+TABLE\\s+(?:IF\\s+EXISTS\\s+)?[`\"]?(?:([A-Za-z0-9_$]+)\\.)?([A-Za-z0-9_$]+)[`\"]?");

    private static final int DEFAULT_TIMEOUT_SEC = 15;
    private static final int MAX_API_ROWS = 2000;
    private static final int MAX_API_CACHE_ENTRIES = 512;
    private static final int MAX_COLLAB_ROWS = 500;
    private static final int MAX_SUBSET_ROOT_ROWS = 2000;
    private static final int MAX_SUBSET_CHILD_ROWS_PER_TABLE = 5000;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final ColumnLineageEdgeMapper lineageMapper;
    private final PublishedDataApiMapper dataApiMapper;
    private final DbParamBaselineSnapshotMapper paramSnapshotMapper;
    private final SqlQualityAssertionMapper qualityAssertionMapper;
    private final LiveCollabQueryRoomMapper collabRoomMapper;
    private final MobilePushSubscriptionMapper mobilePushMapper;

    private final DbInstanceService dbInstanceService;
    private final DbInstanceMapper dbInstanceMapper;
    private final TargetDataSourceManager targetDataSourceManager;
    private final DataMaskingRuleService dataMaskingRuleService;
    private final MaskingEngine maskingEngine;
    private final SensitiveRowBudgetService sensitiveRowBudgetService;
    private final OutboundUrlValidator outboundUrlValidator;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final RealtimeEventBus realtimeEventBus;
    private final OpsActionCardMapper actionCardMapper;
    private final ScheduledReportSubscriptionMapper reportSubMapper;
    private final SavedQueryMapper savedQueryMapper;
    private final TeamSharedQueryMapper teamSharedQueryMapper;
    private final ObjectMapper objectMapper;

    private Clock clock = Clock.systemDefaultZone();
    private PushHttpPoster pushPoster = NextGenGovernanceService::defaultPostPushJson;

    /** 滑动窗口 QPS 限流桶：apiId -> 最近 1000ms 请求时间戳队列 */
    private final ConcurrentHashMap<Long, ArrayDeque<Long>> apiRateWindows = new ConcurrentHashMap<>();

    /** 有界 LRU 内存响应缓存 */
    private final Map<String, CachedApiResponse> apiResponseCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedApiResponse> eldest) {
                    return size() > MAX_API_CACHE_ENTRIES;
                }
            });

    /** 协作房间本地 SSE 订阅通道 */
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> collabRoomEmitters = new ConcurrentHashMap<>();

    @FunctionalInterface
    public interface PushHttpPoster {
        int post(String targetUrl, String jsonPayload, Map<String, String> headers) throws IOException;
    }

    private record CachedApiResponse(long expiresAtMs, Map<String, Object> payload, String sensitivityLevel, int rowCount) {
    }

    @Autowired
    public NextGenGovernanceService(
            ColumnLineageEdgeMapper lineageMapper,
            PublishedDataApiMapper dataApiMapper,
            DbParamBaselineSnapshotMapper paramSnapshotMapper,
            SqlQualityAssertionMapper qualityAssertionMapper,
            LiveCollabQueryRoomMapper collabRoomMapper,
            MobilePushSubscriptionMapper mobilePushMapper,
            DbInstanceService dbInstanceService,
            DbInstanceMapper dbInstanceMapper,
            TargetDataSourceManager targetDataSourceManager,
            @Autowired(required = false) DataMaskingRuleService dataMaskingRuleService,
            @Autowired(required = false) MaskingEngine maskingEngine,
            @Autowired(required = false) SensitiveRowBudgetService sensitiveRowBudgetService,
            @Autowired(required = false) OutboundUrlValidator outboundUrlValidator,
            @Autowired(required = false) DbCredentialCrypto dbCredentialCrypto,
            @Autowired(required = false) RealtimeEventBus realtimeEventBus,
            @Autowired(required = false) OpsActionCardMapper actionCardMapper,
            @Autowired(required = false) ScheduledReportSubscriptionMapper reportSubMapper,
            @Autowired(required = false) SavedQueryMapper savedQueryMapper,
            @Autowired(required = false) TeamSharedQueryMapper teamSharedQueryMapper,
            @Autowired(required = false) ObjectMapper objectMapper) {
        this.lineageMapper = lineageMapper;
        this.dataApiMapper = dataApiMapper;
        this.paramSnapshotMapper = paramSnapshotMapper;
        this.qualityAssertionMapper = qualityAssertionMapper;
        this.collabRoomMapper = collabRoomMapper;
        this.mobilePushMapper = mobilePushMapper;
        this.dbInstanceService = dbInstanceService;
        this.dbInstanceMapper = dbInstanceMapper;
        this.targetDataSourceManager = targetDataSourceManager;
        this.dataMaskingRuleService = dataMaskingRuleService;
        this.maskingEngine = maskingEngine != null ? maskingEngine : new MaskingEngine();
        this.sensitiveRowBudgetService = sensitiveRowBudgetService;
        this.outboundUrlValidator = outboundUrlValidator != null ? outboundUrlValidator : new OutboundUrlValidator();
        this.dbCredentialCrypto = dbCredentialCrypto;
        this.realtimeEventBus = realtimeEventBus;
        this.actionCardMapper = actionCardMapper;
        this.reportSubMapper = reportSubMapper;
        this.savedQueryMapper = savedQueryMapper;
        this.teamSharedQueryMapper = teamSharedQueryMapper;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    public void setPushPoster(PushHttpPoster pushPoster) {
        this.pushPoster = pushPoster != null ? pushPoster : NextGenGovernanceService::defaultPostPushJson;
    }

    public void clearDataApiRuntimeState() {
        apiRateWindows.clear();
        apiResponseCache.clear();
    }

    // =========================================================================
    // 1. 字段级数据血缘解析与变更爆炸半径评估
    // =========================================================================

    public record ColumnOrigin(String sourceDb, String sourceTable, String sourceColumn) {
    }

    public record ExtractedColumnEdge(
            String sourceDb,
            String sourceTable,
            String sourceColumn,
            String targetType,
            String targetName,
            String targetColumn,
            String transformExpr) {
    }

    public record ParsedColumnChange(
            String dbName,
            String tableName,
            String columnName,
            String newColumnName,
            String changeAction) {
    }

    /**
     * 基于 Druid AST 的纯函数字段级投影血缘提取器：
     * 精准追踪 CREATE VIEW / INSERT...SELECT / CTAS / SELECT（含 CTE、子查询、JOIN、表达式变换与别名）
     * 中的 source_table.source_col -> target_col 映射。
     */
    public static List<ExtractedColumnEdge> extractColumnLineageFromSql(
            String sql,
            String dbType,
            String defaultDb,
            String defaultTargetType,
            String defaultTargetName) {
        if (sql == null || sql.isBlank()) {
            return Collections.emptyList();
        }
        String normDefaultDb = normalizeObjName(defaultDb);
        String targetType = (defaultTargetType == null || defaultTargetType.isBlank())
                ? "SQL_QUERY" : defaultTargetType.trim().toUpperCase(Locale.ROOT);
        String targetName = (defaultTargetName == null || defaultTargetName.isBlank())
                ? "adhoc_query" : defaultTargetName.trim();

        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> statements;
        try {
            statements = SQLUtils.parseStatements(sql, druidType);
        } catch (Exception ex) {
            throw new BusinessException("A0400", "SQL 语法树解析失败，无法提取字段级血缘：" + safeShortMsg(ex));
        }
        if (statements == null || statements.isEmpty()) {
            return Collections.emptyList();
        }

        List<ExtractedColumnEdge> allEdges = new ArrayList<>();
        Set<String> dedup = new HashSet<>();

        for (SQLStatement stmt : statements) {
            SQLSelect selectNode = null;
            String stmtTargetType = targetType;
            String stmtTargetName = targetName;
            List<String> explicitTargetCols = Collections.emptyList();

            if (stmt instanceof SQLCreateViewStatement viewStmt) {
                stmtTargetType = "VIEW";
                if (viewStmt.getTableSource() != null && viewStmt.getTableSource().getName() != null) {
                    stmtTargetName = stripQuotes(viewStmt.getTableSource().getName().getSimpleName());
                }
                if (viewStmt.getColumns() != null && !viewStmt.getColumns().isEmpty()) {
                    List<String> vc = new ArrayList<>();
                    for (SQLTableElement el : viewStmt.getColumns()) {
                        if (el instanceof SQLColumnDefinition cd && cd.getName() != null) {
                            vc.add(stripQuotes(cd.getName().getSimpleName()));
                        } else if (el != null) {
                            vc.add(stripQuotes(el.toString()));
                        }
                    }
                    explicitTargetCols = vc;
                }
                selectNode = viewStmt.getSubQuery();
            } else if (stmt instanceof SQLInsertStatement insStmt && insStmt.getQuery() != null) {
                stmtTargetType = "TABLE";
                if (insStmt.getTableName() != null) {
                    stmtTargetName = stripQuotes(insStmt.getTableName().getSimpleName());
                }
                if (insStmt.getColumns() != null && !insStmt.getColumns().isEmpty()) {
                    List<String> ic = new ArrayList<>();
                    for (SQLExpr colExpr : insStmt.getColumns()) {
                        ic.add(stripQuotes(colExpr.toString()));
                    }
                    explicitTargetCols = ic;
                }
                selectNode = insStmt.getQuery();
            } else if (stmt instanceof SQLCreateTableStatement ctStmt && ctStmt.getSelect() != null) {
                stmtTargetType = "TABLE";
                if (ctStmt.getTableName() != null) {
                    stmtTargetName = stripQuotes(ctStmt.getTableName());
                }
                selectNode = ctStmt.getSelect();
            } else if (stmt instanceof SQLSelectStatement selStmt) {
                selectNode = selStmt.getSelect();
            }

            if (selectNode == null) {
                continue;
            }

            List<ProjectedColumn> projections = extractSelectProjections(selectNode, Collections.emptyMap(), normDefaultDb, druidType);
            for (int i = 0; i < projections.size(); i++) {
                ProjectedColumn proj = projections.get(i);
                String tgtCol = (i < explicitTargetCols.size() && !explicitTargetCols.get(i).isBlank())
                        ? explicitTargetCols.get(i) : proj.targetColumn();
                if (tgtCol == null || tgtCol.isBlank()) {
                    tgtCol = "col_" + (i + 1);
                }
                for (ColumnOrigin origin : proj.origins()) {
                    if (origin.sourceTable().isEmpty() || origin.sourceColumn().isEmpty()) continue;
                    String key = (origin.sourceDb() + "|" + origin.sourceTable() + "|" + origin.sourceColumn()
                            + "|" + stmtTargetType + "|" + stmtTargetName + "|" + tgtCol).toLowerCase(Locale.ROOT);
                    if (dedup.add(key)) {
                        allEdges.add(new ExtractedColumnEdge(
                                origin.sourceDb().isEmpty() ? normDefaultDb : origin.sourceDb(),
                                origin.sourceTable(),
                                origin.sourceColumn(),
                                stmtTargetType,
                                stmtTargetName,
                                tgtCol,
                                proj.transformExpr()
                        ));
                    }
                }
            }
        }
        return allEdges;
    }

    private record TableRef(String db, String table) {
    }

    private record ProjectedColumn(String targetColumn, List<ColumnOrigin> origins, String transformExpr) {
    }

    private static List<ProjectedColumn> extractSelectProjections(
            SQLSelect select,
            Map<String, Map<String, List<ColumnOrigin>>> outerCtes,
            String defaultDb,
            DbType druidType) {
        if (select == null || select.getQuery() == null) {
            return Collections.emptyList();
        }
        Map<String, Map<String, List<ColumnOrigin>>> ctes = new LinkedHashMap<>(outerCtes);
        SQLWithSubqueryClause withClause = select.getWithSubQuery();
        if (withClause != null && withClause.getEntries() != null) {
            for (SQLWithSubqueryClause.Entry entry : withClause.getEntries()) {
                if (entry == null || entry.getSubQuery() == null) continue;
                String cteAlias = normalizeObjName(entry.getAlias());
                if (cteAlias.isEmpty()) continue;
                List<ProjectedColumn> cteProj = extractSelectProjections(entry.getSubQuery(), ctes, defaultDb, druidType);
                Map<String, List<ColumnOrigin>> colMap = new LinkedHashMap<>();
                for (int i = 0; i < cteProj.size(); i++) {
                    String cName = cteProj.get(i).targetColumn();
                    if (entry.getColumns() != null && i < entry.getColumns().size()) {
                        cName = stripQuotes(entry.getColumns().get(i).getSimpleName());
                    }
                    colMap.put(cName.toLowerCase(Locale.ROOT), cteProj.get(i).origins());
                }
                ctes.put(cteAlias, colMap);
            }
        }
        return extractQueryProjections(select.getQuery(), ctes, defaultDb, druidType);
    }

    private static List<ProjectedColumn> extractQueryProjections(
            SQLSelectQuery query,
            Map<String, Map<String, List<ColumnOrigin>>> ctes,
            String defaultDb,
            DbType druidType) {
        if (query instanceof SQLUnionQuery union) {
            List<ProjectedColumn> left = extractQueryProjections(union.getLeft(), ctes, defaultDb, druidType);
            List<ProjectedColumn> right = extractQueryProjections(union.getRight(), ctes, defaultDb, druidType);
            int max = Math.max(left.size(), right.size());
            List<ProjectedColumn> merged = new ArrayList<>(max);
            for (int i = 0; i < max; i++) {
                String tgtCol = i < left.size() ? left.get(i).targetColumn()
                        : (i < right.size() ? right.get(i).targetColumn() : ("col_" + (i + 1)));
                LinkedHashSet<ColumnOrigin> origins = new LinkedHashSet<>();
                if (i < left.size()) origins.addAll(left.get(i).origins());
                if (i < right.size()) origins.addAll(right.get(i).origins());
                String tx = i < left.size() ? left.get(i).transformExpr() : "UNION";
                merged.add(new ProjectedColumn(tgtCol, new ArrayList<>(origins), tx));
            }
            return merged;
        }
        if (!(query instanceof SQLSelectQueryBlock qb)) {
            return Collections.emptyList();
        }

        Map<String, TableRef> aliasToTable = new LinkedHashMap<>();
        Map<String, Map<String, List<ColumnOrigin>>> aliasToDerived = new LinkedHashMap<>();
        collectFromBindings(qb.getFrom(), ctes, defaultDb, druidType, aliasToTable, aliasToDerived);

        List<ProjectedColumn> result = new ArrayList<>();
        List<SQLSelectItem> items = qb.getSelectList();
        if (items == null) {
            return result;
        }

        int pos = 0;
        for (SQLSelectItem item : items) {
            pos++;
            if (item == null || item.getExpr() == null) continue;
            SQLExpr expr = item.getExpr();

            // SELECT *
            if (expr instanceof SQLAllColumnExpr) {
                for (Map.Entry<String, Map<String, List<ColumnOrigin>>> de : aliasToDerived.entrySet()) {
                    for (Map.Entry<String, List<ColumnOrigin>> colE : de.getValue().entrySet()) {
                        result.add(new ProjectedColumn(colE.getKey(), colE.getValue(), "DIRECT"));
                    }
                }
                for (TableRef ref : aliasToTable.values()) {
                    result.add(new ProjectedColumn("*", List.of(new ColumnOrigin(ref.db(), ref.table(), "*")), "WILDCARD"));
                }
                continue;
            }
            // SELECT alias.*
            if (expr instanceof SQLPropertyExpr prop && "*".equals(prop.getName())) {
                String owner = normalizeObjName(prop.getOwnernName());
                if (aliasToDerived.containsKey(owner)) {
                    for (Map.Entry<String, List<ColumnOrigin>> colE : aliasToDerived.get(owner).entrySet()) {
                        result.add(new ProjectedColumn(colE.getKey(), colE.getValue(), "DIRECT"));
                    }
                } else if (aliasToTable.containsKey(owner)) {
                    TableRef ref = aliasToTable.get(owner);
                    result.add(new ProjectedColumn("*", List.of(new ColumnOrigin(ref.db(), ref.table(), "*")), "WILDCARD"));
                }
                continue;
            }

            String targetCol = deriveTargetColumnName(item, expr, pos);
            boolean isDirect = (expr instanceof SQLPropertyExpr) || (expr instanceof SQLIdentifierExpr);
            String transformExpr = isDirect ? "DIRECT" : truncate(SQLUtils.toSQLString(expr, druidType).replaceAll("\\s+", " ").trim(), 400);

            LinkedHashSet<ColumnOrigin> origins = new LinkedHashSet<>();
            expr.accept(new SQLASTVisitorAdapter() {
                @Override
                public boolean visit(SQLPropertyExpr prop) {
                    String col = stripQuotes(prop.getName());
                    if (col.isEmpty() || "*".equals(col)) return false;
                    String owner = prop.getOwnernName() != null ? normalizeObjName(prop.getOwnernName()) : "";
                    resolveOriginInto(owner, col, aliasToTable, aliasToDerived, defaultDb, origins);
                    return false;
                }

                @Override
                public boolean visit(SQLIdentifierExpr id) {
                    if (id.getParent() instanceof SQLPropertyExpr || id.getParent() instanceof SQLExprTableSource) {
                        return false;
                    }
                    String col = stripQuotes(id.getName());
                    String lower = col.toLowerCase(Locale.ROOT);
                    if (col.isEmpty() || "true".equals(lower) || "false".equals(lower) || "null".equals(lower)
                            || "current_timestamp".equals(lower) || "current_date".equals(lower)) {
                        return false;
                    }
                    resolveOriginInto("", col, aliasToTable, aliasToDerived, defaultDb, origins);
                    return false;
                }
            });

            if (!origins.isEmpty()) {
                result.add(new ProjectedColumn(targetCol, new ArrayList<>(origins), transformExpr));
            }
        }
        return result;
    }

    private static void collectFromBindings(
            SQLTableSource source,
            Map<String, Map<String, List<ColumnOrigin>>> ctes,
            String defaultDb,
            DbType druidType,
            Map<String, TableRef> aliasToTable,
            Map<String, Map<String, List<ColumnOrigin>>> aliasToDerived) {
        if (source == null) return;
        if (source instanceof SQLJoinTableSource join) {
            collectFromBindings(join.getLeft(), ctes, defaultDb, druidType, aliasToTable, aliasToDerived);
            collectFromBindings(join.getRight(), ctes, defaultDb, druidType, aliasToTable, aliasToDerived);
            return;
        }
        if (source instanceof SQLExprTableSource ts) {
            String rawTable = ts.getTableName() != null ? normalizeObjName(ts.getTableName()) : "";
            String rawSchema = ts.getSchema() != null ? normalizeObjName(ts.getSchema()) : defaultDb;
            String alias = (ts.getAlias() != null && !ts.getAlias().isBlank())
                    ? normalizeObjName(ts.getAlias()) : rawTable;
            if (!rawTable.isEmpty() && ctes.containsKey(rawTable) && (ts.getSchema() == null || ts.getSchema().isBlank())) {
                aliasToDerived.put(alias.isEmpty() ? rawTable : alias, ctes.get(rawTable));
            } else if (!rawTable.isEmpty()) {
                TableRef ref = new TableRef(rawSchema != null ? rawSchema : "", rawTable);
                aliasToTable.put(alias.isEmpty() ? rawTable : alias, ref);
                aliasToTable.putIfAbsent(rawTable, ref);
            }
            return;
        }
        if (source instanceof SQLSubqueryTableSource sub && sub.getSelect() != null) {
            String alias = normalizeObjName(sub.getAlias());
            if (alias.isEmpty()) alias = "_subquery_" + aliasToDerived.size();
            List<ProjectedColumn> subProj = extractSelectProjections(sub.getSelect(), ctes, defaultDb, druidType);
            Map<String, List<ColumnOrigin>> colMap = new LinkedHashMap<>();
            for (ProjectedColumn pc : subProj) {
                colMap.put(pc.targetColumn().toLowerCase(Locale.ROOT), pc.origins());
            }
            aliasToDerived.put(alias, colMap);
            return;
        }
        if (source instanceof SQLUnionQueryTableSource unionTs && unionTs.getUnion() != null) {
            String alias = normalizeObjName(unionTs.getAlias());
            if (alias.isEmpty()) alias = "_union_" + aliasToDerived.size();
            List<ProjectedColumn> subProj = extractQueryProjections(unionTs.getUnion(), ctes, defaultDb, druidType);
            Map<String, List<ColumnOrigin>> colMap = new LinkedHashMap<>();
            for (ProjectedColumn pc : subProj) {
                colMap.put(pc.targetColumn().toLowerCase(Locale.ROOT), pc.origins());
            }
            aliasToDerived.put(alias, colMap);
        }
    }

    private static void resolveOriginInto(
            String owner,
            String colName,
            Map<String, TableRef> aliasToTable,
            Map<String, Map<String, List<ColumnOrigin>>> aliasToDerived,
            String defaultDb,
            Set<ColumnOrigin> out) {
        String colNorm = colName.trim();
        String colLower = colNorm.toLowerCase(Locale.ROOT);
        if (!owner.isEmpty()) {
            if (aliasToDerived.containsKey(owner)) {
                List<ColumnOrigin> mapped = aliasToDerived.get(owner).get(colLower);
                if (mapped != null) {
                    out.addAll(mapped);
                }
                return;
            }
            TableRef ref = aliasToTable.get(owner);
            if (ref != null) {
                out.add(new ColumnOrigin(ref.db(), ref.table(), colNorm));
                return;
            }
            // Fallback: owner might be an unaliased table name
            out.add(new ColumnOrigin(defaultDb, owner, colNorm));
            return;
        }

        // Unqualified column reference: check derived/CTE tables first for an exact column match
        for (Map<String, List<ColumnOrigin>> derivedCols : aliasToDerived.values()) {
            List<ColumnOrigin> mapped = derivedCols.get(colLower);
            if (mapped != null && !mapped.isEmpty()) {
                out.addAll(mapped);
                return;
            }
        }
        // Then map to physical table(s) in FROM
        LinkedHashSet<TableRef> distinctTables = new LinkedHashSet<>(aliasToTable.values());
        if (!distinctTables.isEmpty()) {
            TableRef first = distinctTables.iterator().next();
            out.add(new ColumnOrigin(first.db(), first.table(), colNorm));
        }
    }

    private static String deriveTargetColumnName(SQLSelectItem item, SQLExpr expr, int position) {
        if (item.getAlias() != null && !item.getAlias().isBlank()) {
            return stripQuotes(item.getAlias());
        }
        if (expr instanceof SQLPropertyExpr prop) {
            return stripQuotes(prop.getName());
        }
        if (expr instanceof SQLIdentifierExpr id) {
            return stripQuotes(id.getName());
        }
        return "col_" + position;
    }

    /**
     * 解析 ALTER TABLE DROP/MODIFY/CHANGE/RENAME COLUMN 或 DROP TABLE 变更语句，定位受影响列清单
     */
    public static List<ParsedColumnChange> parseAlterColumnChanges(String ddlSql, String dbType, String defaultDb) {
        if (ddlSql == null || ddlSql.isBlank()) {
            return Collections.emptyList();
        }
        List<ParsedColumnChange> changes = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String normDefaultDb = normalizeObjName(defaultDb);

        try {
            DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
            List<SQLStatement> stmts = SQLUtils.parseStatements(ddlSql, druidType);
            if (stmts != null) {
                for (SQLStatement stmt : stmts) {
                    if (stmt instanceof SQLAlterTableStatement alter) {
                        String tbl = alter.getTableName() != null ? normalizeObjName(alter.getTableName()) : "";
                        String sch = alter.getSchema() != null && !alter.getSchema().isBlank()
                                ? normalizeObjName(alter.getSchema()) : normDefaultDb;
                        for (SQLAlterTableItem item : alter.getItems()) {
                            if (item instanceof SQLAlterTableDropColumnItem dropItem && dropItem.getColumns() != null) {
                                for (SQLName cn : dropItem.getColumns()) {
                                    addParsedChange(changes, seen, sch, tbl, stripQuotes(cn.getSimpleName()), null, "DROP_COLUMN");
                                }
                            } else if (item instanceof MySqlAlterTableModifyColumn mod && mod.getNewColumnDefinition() != null) {
                                String col = stripQuotes(mod.getNewColumnDefinition().getName().getSimpleName());
                                addParsedChange(changes, seen, sch, tbl, col, col, "MODIFY_COLUMN");
                            } else if (item instanceof MySqlAlterTableChangeColumn chg && chg.getColumnName() != null) {
                                String oldCol = stripQuotes(chg.getColumnName().getSimpleName());
                                String newCol = chg.getNewColumnDefinition() != null
                                        ? stripQuotes(chg.getNewColumnDefinition().getName().getSimpleName()) : oldCol;
                                addParsedChange(changes, seen, sch, tbl, oldCol, newCol, "CHANGE_COLUMN");
                            } else if (item instanceof SQLAlterTableRenameColumn ren && ren.getColumn() != null) {
                                String oldCol = stripQuotes(ren.getColumn().getSimpleName());
                                String newCol = ren.getTo() != null ? stripQuotes(ren.getTo().getSimpleName()) : oldCol;
                                addParsedChange(changes, seen, sch, tbl, oldCol, newCol, "RENAME_COLUMN");
                            } else if (item instanceof SQLAlterTableAlterColumn alt && alt.getColumn() != null) {
                                String col = stripQuotes(alt.getColumn().getName().getSimpleName());
                                addParsedChange(changes, seen, sch, tbl, col, col, "MODIFY_COLUMN");
                            }
                        }
                    } else if (stmt instanceof SQLDropTableStatement dropTbl && dropTbl.getTableSources() != null) {
                        for (SQLExprTableSource ts : dropTbl.getTableSources()) {
                            String tbl = normalizeObjName(ts.getTableName());
                            String sch = ts.getSchema() != null && !ts.getSchema().isBlank()
                                    ? normalizeObjName(ts.getSchema()) : normDefaultDb;
                            addParsedChange(changes, seen, sch, tbl, "*", null, "DROP_TABLE");
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall through to regex fallback
        }

        if (changes.isEmpty()) {
            Matcher mDrop = ALTER_DROP_COL_RE.matcher(ddlSql);
            while (mDrop.find()) {
                addParsedChange(changes, seen, mDrop.group(1) != null ? normalizeObjName(mDrop.group(1)) : normDefaultDb,
                        normalizeObjName(mDrop.group(2)), mDrop.group(3), null, "DROP_COLUMN");
            }
            Matcher mChg = ALTER_CHANGE_COL_RE.matcher(ddlSql);
            while (mChg.find()) {
                addParsedChange(changes, seen, mChg.group(1) != null ? normalizeObjName(mChg.group(1)) : normDefaultDb,
                        normalizeObjName(mChg.group(2)), mChg.group(3), mChg.group(4), "CHANGE_COLUMN");
            }
            Matcher mMod = ALTER_MODIFY_COL_RE.matcher(ddlSql);
            while (mMod.find()) {
                addParsedChange(changes, seen, mMod.group(1) != null ? normalizeObjName(mMod.group(1)) : normDefaultDb,
                        normalizeObjName(mMod.group(2)), mMod.group(3), mMod.group(3), "MODIFY_COLUMN");
            }
            Matcher mDt = DROP_TABLE_RE.matcher(ddlSql);
            while (mDt.find()) {
                addParsedChange(changes, seen, mDt.group(1) != null ? normalizeObjName(mDt.group(1)) : normDefaultDb,
                        normalizeObjName(mDt.group(2)), "*", null, "DROP_TABLE");
            }
        }
        return changes;
    }

    private static void addParsedChange(List<ParsedColumnChange> list, Set<String> seen,
                                        String db, String tbl, String col, String newCol, String action) {
        if (tbl == null || tbl.isBlank() || col == null || col.isBlank()) return;
        String key = (nz(db) + "|" + tbl + "|" + col + "|" + action).toLowerCase(Locale.ROOT);
        if (seen.add(key)) {
            list.add(new ParsedColumnChange(nz(db), tbl.toLowerCase(Locale.ROOT), col.trim(), newCol, action));
        }
    }

    /**
     * 解析 SQL 或扫描当前实例下的视图/操作卡片/定时报表/收藏查询，提取并持久化字段级血缘与继承脱敏级别
     */
    public Map<String, Object> analyzeColumnLineage(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = str(req.get("dbName"));
        String sql = req.get("sql") != null ? String.valueOf(req.get("sql")).trim() : "";
        String targetType = str(req.get("targetType")).isEmpty() ? "SQL_QUERY" : str(req.get("targetType")).toUpperCase(Locale.ROOT);
        String targetRefId = str(req.get("targetRefId"));
        String targetName = str(req.get("targetName")).isEmpty() ? "adhoc_query" : str(req.get("targetName"));
        boolean persist = !Boolean.FALSE.equals(parseBool(req.get("persist")));
        boolean scanWorkspaceAssets = Boolean.TRUE.equals(parseBool(req.get("scanWorkspaceAssets")));

        DbInstance inst = null;
        String dbType = str(req.get("dbType")).isEmpty() ? "mysql" : str(req.get("dbType")).toLowerCase(Locale.ROOT);
        if (instanceId != null) {
            inst = dbInstanceService.requireInstanceAccess(instanceId, user);
            dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
            if (dbName.isEmpty() && inst.getDatabaseName() != null) {
                dbName = inst.getDatabaseName().trim();
            }
        }
        if (!dbName.isEmpty()) {
            dbName = requireSafeDbName(dbName, "数据库");
        }

        List<DataMaskingRule> activeRules = (instanceId != null && dataMaskingRuleService != null)
                ? dataMaskingRuleService.listActiveRulesForInstance(instanceId)
                : Collections.emptyList();

        String tenantId = currentTenant(user);
        List<ColumnLineageEdge> produced = new ArrayList<>();

        if (!sql.isEmpty()) {
            List<ExtractedColumnEdge> extracted = extractColumnLineageFromSql(sql, dbType, dbName, targetType, targetName);
            produced.addAll(buildAndPersistLineageEdges(tenantId, instanceId != null ? instanceId : 0L,
                    dbName, targetRefId, extracted, activeRules, persist && instanceId != null));
        }

        int scannedAssets = 0;
        if (scanWorkspaceAssets && instanceId != null) {
            scannedAssets = harvestWorkspaceColumnLineage(tenantId, inst, dbType, dbName, activeRules, produced, persist);
        }

        if (sql.isEmpty() && !scanWorkspaceAssets) {
            throw new BusinessException("A0400", "请提供待分析的 SQL 语句，或开启 scanWorkspaceAssets 自动扫描当前实例资产");
        }

        Map<String, Object> graph = buildColumnLineageGraphPayload(instanceId, dbName, "", "", produced);
        graph.put("persisted", persist && instanceId != null);
        graph.put("scannedAssets", scannedAssets);
        return graph;
    }

    private int harvestWorkspaceColumnLineage(
            String tenantId,
            DbInstance inst,
            String dbType,
            String dbName,
            List<DataMaskingRule> activeRules,
            List<ColumnLineageEdge> collector,
            boolean persist) {
        int count = 0;
        Long instanceId = inst.getId();

        // 1. 运营操作卡片
        if (actionCardMapper != null) {
            try {
                QueryWrapper<OpsActionCard> qw = new QueryWrapper<OpsActionCard>()
                        .eq("tenant_id", tenantId).eq("instance_id", instanceId).last("LIMIT 100");
                if (!dbName.isEmpty()) qw.eq("db_name", dbName);
                List<OpsActionCard> cards = actionCardMapper.selectList(qw);
                if (cards != null) {
                    for (OpsActionCard card : cards) {
                        if (card.getParameterizedSql() == null || card.getParameterizedSql().isBlank()) continue;
                        try {
                            String sampleSql = UltimatePlatformService.compileNamedSqlToPrepared(card.getParameterizedSql())
                                    .jdbcSql().replace("?", "'1'");
                            List<ExtractedColumnEdge> edges = extractColumnLineageFromSql(
                                    sampleSql, dbType, card.getDbName(), "ACTION_CARD", card.getTitle());
                            collector.addAll(buildAndPersistLineageEdges(tenantId, instanceId, card.getDbName(),
                                    String.valueOf(card.getId()), edges, activeRules, persist));
                            count++;
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        // 2. 定时脱敏报表订阅
        if (reportSubMapper != null) {
            try {
                QueryWrapper<ScheduledReportSubscription> qw = new QueryWrapper<ScheduledReportSubscription>()
                        .eq("tenant_id", tenantId).eq("instance_id", instanceId).last("LIMIT 100");
                if (!dbName.isEmpty()) qw.eq("db_name", dbName);
                List<ScheduledReportSubscription> subs = reportSubMapper.selectList(qw);
                if (subs != null) {
                    for (ScheduledReportSubscription sub : subs) {
                        if (sub.getSqlQuery() == null || sub.getSqlQuery().isBlank()) continue;
                        try {
                            List<ExtractedColumnEdge> edges = extractColumnLineageFromSql(
                                    sub.getSqlQuery(), dbType, sub.getDbName(), "REPORT_SUBSCRIPTION", sub.getTitle());
                            collector.addAll(buildAndPersistLineageEdges(tenantId, instanceId, sub.getDbName(),
                                    String.valueOf(sub.getId()), edges, activeRules, persist));
                            count++;
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        // 3. 个人收藏查询
        if (savedQueryMapper != null) {
            try {
                QueryWrapper<SavedQuery> qw = new QueryWrapper<SavedQuery>()
                        .eq("tenant_id", tenantId).eq("instance_id", instanceId).last("LIMIT 100");
                if (!dbName.isEmpty()) qw.eq("db_name", dbName);
                List<SavedQuery> queries = savedQueryMapper.selectList(qw);
                if (queries != null) {
                    for (SavedQuery sq : queries) {
                        if (sq.getSqlText() == null || sq.getSqlText().isBlank()) continue;
                        try {
                            List<ExtractedColumnEdge> edges = extractColumnLineageFromSql(
                                    sq.getSqlText(), dbType, sq.getDbName(), "SAVED_QUERY", sq.getTitle());
                            collector.addAll(buildAndPersistLineageEdges(tenantId, instanceId, sq.getDbName(),
                                    String.valueOf(sq.getId()), edges, activeRules, persist));
                            count++;
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        // 4. 团队共享查询
        if (teamSharedQueryMapper != null) {
            try {
                QueryWrapper<TeamSharedQuery> qw = new QueryWrapper<TeamSharedQuery>()
                        .eq("tenant_id", tenantId).eq("instance_id", instanceId).last("LIMIT 100");
                if (!dbName.isEmpty()) qw.eq("db_name", dbName);
                List<TeamSharedQuery> shared = teamSharedQueryMapper.selectList(qw);
                if (shared != null) {
                    for (TeamSharedQuery tsq : shared) {
                        if (tsq.getSqlTemplate() == null || tsq.getSqlTemplate().isBlank()) continue;
                        try {
                            String sampleSql = UltimatePlatformService.compileNamedSqlToPrepared(tsq.getSqlTemplate())
                                    .jdbcSql().replace("?", "'1'");
                            List<ExtractedColumnEdge> edges = extractColumnLineageFromSql(
                                    sampleSql, dbType, tsq.getDbName(), "SAVED_QUERY", tsq.getTitle());
                            collector.addAll(buildAndPersistLineageEdges(tenantId, instanceId, tsq.getDbName(),
                                    String.valueOf(tsq.getId()), edges, activeRules, persist));
                            count++;
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        // 5. 实时数据库视图定义
        if (targetDataSourceManager != null && !dbName.isEmpty() && (isMysqlFamily(dbType) || isPostgresFamily(dbType))) {
            try (Connection conn = openReadPreferredConnection(inst, dbType, dbName, 10)) {
                String viewSql = isMysqlFamily(dbType)
                        ? "SELECT TABLE_NAME, VIEW_DEFINITION FROM information_schema.VIEWS WHERE TABLE_SCHEMA = ? LIMIT 100"
                        : "SELECT table_name, view_definition FROM information_schema.views WHERE table_schema IN (?, 'public') LIMIT 100";
                try (PreparedStatement ps = conn.prepareStatement(viewSql)) {
                    ps.setQueryTimeout(10);
                    ps.setString(1, dbName);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String vName = rs.getString(1);
                            String vDef = rs.getString(2);
                            if (vName == null || vDef == null || vDef.isBlank()) continue;
                            try {
                                List<ExtractedColumnEdge> edges = extractColumnLineageFromSql(
                                        vDef, dbType, dbName, "VIEW", vName);
                                collector.addAll(buildAndPersistLineageEdges(tenantId, instanceId, dbName,
                                        vName, edges, activeRules, persist));
                                count++;
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            } catch (Exception ex) {
                log.debug("[ColumnLineage] 跳过在线视图采集 instance={}: {}", instanceId, ex.getMessage());
            }
        }
        return count;
    }

    private List<ColumnLineageEdge> buildAndPersistLineageEdges(
            String tenantId,
            Long instanceId,
            String fallbackDb,
            String targetRefId,
            List<ExtractedColumnEdge> extracted,
            List<DataMaskingRule> activeRules,
            boolean persist) {
        if (extracted.isEmpty()) {
            return Collections.emptyList();
        }
        Date now = nowDate();
        // 按 targetType + targetName 分组幂等覆盖，防止重复扫描堆积旧边
        if (persist && lineageMapper != null) {
            Set<String> cleaned = new HashSet<>();
            for (ExtractedColumnEdge e : extracted) {
                String k = e.targetType() + "|" + e.targetName();
                if (cleaned.add(k)) {
                    lineageMapper.delete(new QueryWrapper<ColumnLineageEdge>()
                            .eq("tenant_id", tenantId)
                            .eq("source_instance_id", instanceId)
                            .eq("target_type", e.targetType())
                            .eq("target_name", e.targetName()));
                }
            }
        }

        List<ColumnLineageEdge> saved = new ArrayList<>(extracted.size());
        for (ExtractedColumnEdge e : extracted) {
            String srcDb = !e.sourceDb().isEmpty() ? e.sourceDb() : nz(fallbackDb);
            String maskLevel = resolveInheritedMaskLevel(srcDb, e.sourceTable(), e.sourceColumn(), activeRules);
            ColumnLineageEdge entity = ColumnLineageEdge.builder()
                    .tenantId(tenantId)
                    .sourceInstanceId(instanceId)
                    .sourceDb(truncate(srcDb.isEmpty() ? "default" : srcDb, 128))
                    .sourceTable(truncate(e.sourceTable(), 128))
                    .sourceColumn(truncate(e.sourceColumn(), 128))
                    .targetType(truncate(e.targetType(), 32))
                    .targetRefId(targetRefId != null && !targetRefId.isBlank() ? truncate(targetRefId, 128) : null)
                    .targetName(truncate(e.targetName(), 160))
                    .targetColumn(truncate(e.targetColumn(), 128))
                    .transformExpr(e.transformExpr())
                    .inheritedMaskLevel(maskLevel)
                    .updatedAt(now)
                    .build();
            if (persist && lineageMapper != null) {
                lineageMapper.insert(entity);
            }
            saved.add(entity);
        }
        return saved;
    }

    public static String resolveInheritedMaskLevel(String dbName, String tableName, String columnName,
                                                   List<DataMaskingRule> activeRules) {
        if (activeRules == null || activeRules.isEmpty() || tableName == null || columnName == null) {
            return null;
        }
        List<DataMaskingRule> matched = new ArrayList<>();
        for (DataMaskingRule r : activeRules) {
            if (r == null) continue;
            if (r.getStatus() != null && r.getStatus() == 0) continue;
            boolean dbOk = r.getDbName() == null || r.getDbName().isBlank() || dbName == null || dbName.isBlank()
                    || r.getDbName().equalsIgnoreCase(dbName);
            boolean tblOk = r.getTableName() == null || r.getTableName().isBlank()
                    || r.getTableName().equalsIgnoreCase(tableName);
            boolean colOk = "*".equals(columnName)
                    || (r.getColumnName() != null && r.getColumnName().equalsIgnoreCase(columnName));
            if (dbOk && tblOk && colOk) {
                matched.add(r);
            }
        }
        if (matched.isEmpty()) {
            return null;
        }
        return SensitiveRowBudgetService.classifySensitivityLevel(matched);
    }

    public Map<String, Object> getColumnLineageGraph(SysUser user, Long instanceId, String dbName,
                                                     String tableName, String columnName, String targetType) {
        requireUser(user);
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
        }
        String tenantId = currentTenant(user);
        QueryWrapper<ColumnLineageEdge> qw = new QueryWrapper<ColumnLineageEdge>()
                .eq("tenant_id", tenantId)
                .orderByDesc("updated_at")
                .orderByDesc("id")
                .last("LIMIT 500");
        if (instanceId != null) qw.eq("source_instance_id", instanceId);
        if (dbName != null && !dbName.isBlank()) qw.eq("source_db", requireSafeDbName(dbName, "数据库"));
        if (tableName != null && !tableName.isBlank()) qw.eq("source_table", normalizeObjName(tableName));
        if (columnName != null && !columnName.isBlank()) qw.eq("source_column", columnName.trim());
        if (targetType != null && !targetType.isBlank()) qw.eq("target_type", targetType.trim().toUpperCase(Locale.ROOT));

        List<ColumnLineageEdge> rows = lineageMapper.selectList(qw);
        if (rows == null) rows = Collections.emptyList();
        return buildColumnLineageGraphPayload(instanceId, nz(dbName), nz(tableName), nz(columnName), rows);
    }

    /**
     * 评估 ALTER TABLE DROP/MODIFY/CHANGE COLUMN 的精准下游爆炸半径（支持多跳传播与风险定级）
     */
    public Map<String, Object> evaluateColumnImpactRadius(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = str(req.get("dbName"));
        String ddlSql = req.get("ddlSql") != null ? String.valueOf(req.get("ddlSql")).trim()
                : (req.get("sql") != null ? String.valueOf(req.get("sql")).trim() : "");
        String manualTable = str(req.get("tableName"));
        String manualCol = str(req.get("columnName"));
        String manualAction = str(req.get("changeAction")).isEmpty() ? "MODIFY_COLUMN" : str(req.get("changeAction")).toUpperCase(Locale.ROOT);

        String dbType = "mysql";
        if (instanceId != null) {
            DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, user);
            dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
            if (dbName.isEmpty() && inst.getDatabaseName() != null) {
                dbName = inst.getDatabaseName().trim();
            }
        }

        List<ParsedColumnChange> changes = new ArrayList<>();
        if (!ddlSql.isEmpty()) {
            changes.addAll(parseAlterColumnChanges(ddlSql, dbType, dbName));
        }
        if (changes.isEmpty() && !manualTable.isEmpty() && !manualCol.isEmpty()) {
            changes.add(new ParsedColumnChange(normalizeObjName(dbName), normalizeObjName(manualTable),
                    manualCol.trim(), null, manualAction));
        }
        if (changes.isEmpty()) {
            throw new BusinessException("A0400", "未在输入 DDL 中识别到 ALTER TABLE DROP/MODIFY/CHANGE COLUMN 语句，请检查 SQL 或显式指定 tableName/columnName");
        }

        String tenantId = currentTenant(user);
        QueryWrapper<ColumnLineageEdge> qw = new QueryWrapper<ColumnLineageEdge>()
                .eq("tenant_id", tenantId)
                .last("LIMIT 1000");
        if (instanceId != null) {
            qw.eq("source_instance_id", instanceId);
        }
        List<ColumnLineageEdge> allTenantEdges = lineageMapper.selectList(qw);
        if (allTenantEdges == null) allTenantEdges = Collections.emptyList();

        List<DataMaskingRule> activeRules = (instanceId != null && dataMaskingRuleService != null)
                ? dataMaskingRuleService.listActiveRulesForInstance(instanceId)
                : Collections.emptyList();

        // BFS 多跳下游传播
        List<Map<String, Object>> impactedTargets = new ArrayList<>();
        Set<String> visitedTargetKeys = new HashSet<>();
        Map<String, Integer> affectedByType = new LinkedHashMap<>();
        int maxMaskRank = 0;
        boolean hasDrop = false;
        boolean hasRenameOrChange = false;

        Deque<String[]> queue = new ArrayDeque<>();
        for (ParsedColumnChange chg : changes) {
            if ("DROP_COLUMN".equals(chg.changeAction()) || "DROP_TABLE".equals(chg.changeAction())) {
                hasDrop = true;
            }
            if ("CHANGE_COLUMN".equals(chg.changeAction()) || "RENAME_COLUMN".equals(chg.changeAction())) {
                hasRenameOrChange = true;
            }
            String directMask = resolveInheritedMaskLevel(chg.dbName(), chg.tableName(), chg.columnName(), activeRules);
            maxMaskRank = Math.max(maxMaskRank, maskLevelRank(directMask));
            queue.add(new String[]{chg.tableName(), chg.columnName(), "1", chg.changeAction()});
        }

        Set<String> expandedSources = new HashSet<>();
        while (!queue.isEmpty()) {
            String[] cur = queue.poll();
            String curTable = cur[0];
            String curCol = cur[1];
            int hop = Integer.parseInt(cur[2]);
            String action = cur[3];
            if (hop > 5) continue;

            String srcKey = (curTable + "|" + curCol).toLowerCase(Locale.ROOT);
            if (!expandedSources.add(srcKey)) continue;

            for (ColumnLineageEdge edge : allTenantEdges) {
                if (edge == null || edge.getSourceTable() == null) continue;
                if (!edge.getSourceTable().equalsIgnoreCase(curTable)) continue;
                boolean colMatches = "*".equals(curCol)
                        || "*".equals(edge.getSourceColumn())
                        || (edge.getSourceColumn() != null && edge.getSourceColumn().equalsIgnoreCase(curCol));
                if (!colMatches) continue;

                String tKey = (edge.getTargetType() + "|" + edge.getTargetName() + "|" + edge.getTargetColumn()).toLowerCase(Locale.ROOT);
                if (visitedTargetKeys.add(tKey)) {
                    String maskLvl = edge.getInheritedMaskLevel();
                    if (maskLvl == null) {
                        maskLvl = resolveInheritedMaskLevel(edge.getSourceDb(), edge.getSourceTable(), edge.getSourceColumn(), activeRules);
                    }
                    maxMaskRank = Math.max(maxMaskRank, maskLevelRank(maskLvl));
                    String tType = nz(edge.getTargetType()).isEmpty() ? "SQL_QUERY" : edge.getTargetType();
                    affectedByType.merge(tType, 1, Integer::sum);

                    Map<String, Object> hit = new LinkedHashMap<>();
                    hit.put("hop", hop);
                    hit.put("changeAction", action);
                    hit.put("sourceTable", edge.getSourceTable());
                    hit.put("sourceColumn", edge.getSourceColumn());
                    hit.put("targetType", tType);
                    hit.put("targetRefId", edge.getTargetRefId());
                    hit.put("targetName", edge.getTargetName());
                    hit.put("targetColumn", edge.getTargetColumn());
                    hit.put("transformExpr", edge.getTransformExpr());
                    hit.put("inheritedMaskLevel", maskLvl);
                    impactedTargets.add(hit);

                    // 视图或派生表继续向下游传播
                    if ("VIEW".equalsIgnoreCase(tType) || "TABLE".equalsIgnoreCase(tType)) {
                        queue.add(new String[]{normalizeObjName(edge.getTargetName()), edge.getTargetColumn(), String.valueOf(hop + 1), action});
                    }
                }
            }
        }

        String highestMask = rankToMaskLevel(maxMaskRank);
        boolean hitsServiceOrReport = affectedByType.containsKey("VIEW")
                || affectedByType.containsKey("ACTION_CARD")
                || affectedByType.containsKey("REPORT_SUBSCRIPTION")
                || affectedByType.containsKey("PUBLISHED_API")
                || affectedByType.containsKey("TABLE");

        String riskGrade;
        if ((hasDrop && !impactedTargets.isEmpty()) || (hasDrop && maxMaskRank >= 3) || (hasRenameOrChange && hitsServiceOrReport)) {
            riskGrade = "CRITICAL";
        } else if (!impactedTargets.isEmpty() && (hitsServiceOrReport || maxMaskRank >= 3 || hasRenameOrChange)) {
            riskGrade = "HIGH";
        } else if (!impactedTargets.isEmpty() || hasDrop) {
            riskGrade = "MEDIUM";
        } else {
            riskGrade = "LOW";
        }

        List<String> recommendations = new ArrayList<>();
        if (hasDrop && !impactedTargets.isEmpty()) {
            recommendations.add("检测到删除列操作将直接击穿 " + impactedTargets.size() + " 个下游依赖对象，建议先下线或改写受影响视图/报表/操作卡片后再变更");
        }
        if (hasRenameOrChange && !impactedTargets.isEmpty()) {
            recommendations.add("建议采用双写过渡列方案（新增目标列 → 迁移下游引用 → 延迟下线旧列），避免零停机窗口中断");
        }
        if (maxMaskRank >= 3) {
            recommendations.add("本次变更涉及 " + highestMask + " 高敏脱敏列，变更后必须复核脱敏规则与数据服务接口字段映射");
        }
        if (recommendations.isEmpty()) {
            recommendations.add("当前血缘台账未发现下游直接断裂对象，建议结合 SQL 质量断言套件完成变更后验收");
        }

        List<Map<String, Object>> parsedChangeViews = new ArrayList<>();
        for (ParsedColumnChange c : changes) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("dbName", c.dbName());
            cm.put("tableName", c.tableName());
            cm.put("columnName", c.columnName());
            cm.put("newColumnName", c.newColumnName());
            cm.put("changeAction", c.changeAction());
            parsedChangeViews.add(cm);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", instanceId);
        out.put("dbName", dbName);
        out.put("parsedChanges", parsedChangeViews);
        out.put("impactedTargets", impactedTargets);
        out.put("impactedCount", impactedTargets.size());
        out.put("affectedByType", affectedByType);
        out.put("highestInheritedMaskLevel", highestMask);
        out.put("riskGrade", riskGrade);
        out.put("recommendations", recommendations);
        out.put("summary", "爆炸半径评估完成：风险等级 [" + riskGrade + "]，共命中 " + impactedTargets.size()
                + " 个下游受影响字段依赖" + (highestMask != null ? ("（最高继承脱敏级别 " + highestMask + "）") : ""));
        return out;
    }

    private Map<String, Object> buildColumnLineageGraphPayload(Long instanceId, String dbName,
                                                               String tableName, String columnName,
                                                               List<ColumnLineageEdge> edges) {
        Map<String, Map<String, Object>> nodeMap = new LinkedHashMap<>();
        List<Map<String, Object>> edgeViews = new ArrayList<>(edges.size());
        int sensitiveCount = 0;
        int maxMaskRank = 0;
        Map<String, Integer> targetTypeCounts = new LinkedHashMap<>();

        int seq = 1;
        for (ColumnLineageEdge e : edges) {
            String srcNodeId = "src:" + nz(e.getSourceTable()) + "." + nz(e.getSourceColumn());
            String tgtNodeId = "tgt:" + nz(e.getTargetType()) + ":" + nz(e.getTargetName()) + "." + nz(e.getTargetColumn());
            String maskLvl = e.getInheritedMaskLevel();
            int rank = maskLevelRank(maskLvl);
            if (rank > 0) {
                sensitiveCount++;
                maxMaskRank = Math.max(maxMaskRank, rank);
            }
            targetTypeCounts.merge(nz(e.getTargetType()), 1, Integer::sum);

            nodeMap.computeIfAbsent(srcNodeId, k -> {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("id", srcNodeId);
                n.put("kind", "SOURCE_COLUMN");
                n.put("dbName", e.getSourceDb());
                n.put("tableName", e.getSourceTable());
                n.put("columnName", e.getSourceColumn());
                n.put("label", e.getSourceTable() + "." + e.getSourceColumn());
                n.put("maskLevel", maskLvl);
                return n;
            });
            nodeMap.computeIfAbsent(tgtNodeId, k -> {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("id", tgtNodeId);
                n.put("kind", "TARGET_COLUMN");
                n.put("targetType", e.getTargetType());
                n.put("targetName", e.getTargetName());
                n.put("columnName", e.getTargetColumn());
                n.put("label", e.getTargetName() + "." + e.getTargetColumn());
                n.put("maskLevel", maskLvl);
                return n;
            });

            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("id", e.getId() != null ? e.getId() : ("e" + (seq++)));
            ev.put("source", srcNodeId);
            ev.put("target", tgtNodeId);
            ev.put("sourceDb", e.getSourceDb());
            ev.put("sourceTable", e.getSourceTable());
            ev.put("sourceColumn", e.getSourceColumn());
            ev.put("targetType", e.getTargetType());
            ev.put("targetRefId", e.getTargetRefId());
            ev.put("targetName", e.getTargetName());
            ev.put("targetColumn", e.getTargetColumn());
            ev.put("transformExpr", e.getTransformExpr());
            ev.put("inheritedMaskLevel", maskLvl);
            ev.put("updatedAt", e.getUpdatedAt());
            edgeViews.add(ev);
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("totalNodes", nodeMap.size());
        stats.put("totalEdges", edgeViews.size());
        stats.put("sensitiveEdges", sensitiveCount);
        stats.put("maxInheritedMaskLevel", rankToMaskLevel(maxMaskRank));
        stats.put("targetTypeCounts", targetTypeCounts);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", instanceId);
        out.put("dbName", dbName);
        out.put("tableName", tableName);
        out.put("columnName", columnName);
        out.put("nodes", new ArrayList<>(nodeMap.values()));
        out.put("edges", edgeViews);
        out.put("totalEdges", edgeViews.size());
        out.put("sensitiveEdgesCount", sensitiveCount);
        out.put("maxInheritedMaskLevel", rankToMaskLevel(maxMaskRank));
        out.put("stats", stats);
        out.put("summary", "字段级血缘共包含 " + nodeMap.size() + " 个字段节点、" + edgeViews.size() + " 条投影映射边（含敏感脱敏传播边 " + sensitiveCount + " 条）");
        return out;
    }

    // =========================================================================
    // 2. 低代码受控脱敏数据服务 API
    // =========================================================================

    public List<Map<String, Object>> listPublishedDataApis(SysUser user, Long instanceId, Boolean includeDisabled) {
        requireUser(user);
        QueryWrapper<PublishedDataApi> qw = new QueryWrapper<PublishedDataApi>()
                .eq("tenant_id", currentTenant(user))
                .orderByDesc("updated_at")
                .orderByDesc("id")
                .last("LIMIT 200");
        if (instanceId != null) qw.eq("instance_id", instanceId);
        if (!Boolean.TRUE.equals(includeDisabled)) qw.eq("enabled", 1);

        List<PublishedDataApi> rows = dataApiMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (PublishedDataApi api : rows) {
                out.add(toPublishedDataApiView(api));
            }
        }
        return out;
    }

    public Map<String, Object> savePublishedDataApi(SysUser user, Map<String, Object> req) {
        requireUser(user);
        String title = str(req.get("title"));
        String pathSlug = str(req.get("pathSlug")).toLowerCase(Locale.ROOT);
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        String parameterizedSql = req.get("parameterizedSql") != null ? String.valueOf(req.get("parameterizedSql")).trim() : "";

        if (title.isEmpty()) throw new BusinessException("A0400", "数据服务接口名称不能为空");
        if (!SAFE_SLUG.matcher(pathSlug).matches()) {
            throw new BusinessException("A0400", "接口路径标识 pathSlug 仅允许小写字母、数字、下划线与连字符（2~121位，须以字母或数字开头）");
        }
        if (instanceId == null) throw new BusinessException("A0400", "必须指定绑定的数据库实例");
        if (parameterizedSql.isEmpty()) throw new BusinessException("A0400", "参数化只读 SQL 不能为空");

        DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());

        UltimatePlatformService.CompiledPreparedSql compiled =
                UltimatePlatformService.compileNamedSqlToPrepared(parameterizedSql);

        Object rawSchema = req.get("paramsSchema") != null ? req.get("paramsSchema") : req.get("paramsSchemaJson");
        List<Map<String, Object>> normalizedParams = normalizeApiParamsSchema(rawSchema, compiled.paramNames());

        String sampleSql = buildSampleSqlForReadOnlyValidation(parameterizedSql, normalizedParams, SqlDialect.of(dbType));
        SqlQueryService.validateReadOnlySql(sampleSql, false, dbType);

        // 预先拦截敏感列侧信道
        List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                ? dataMaskingRuleService.listActiveRulesForInstance(instanceId) : Collections.emptyList();
        if (!activeRules.isEmpty()) {
            List<SqlMaskingResolver.SideChannelViolation> violations =
                    SqlMaskingResolver.detectSensitiveSideChannelViolations(sampleSql, dbType, dbName, activeRules);
            if (!violations.isEmpty()) {
                throw new BusinessException("A0403",
                        "安全拦截：数据服务 SQL 涉及敏感列 [" + violations.get(0).column() + "] 侧信道风险（" + violations.get(0).reason() + "）");
            }
        }

        int qpsLimit = parseInt(req.get("qpsLimit")) != null ? Math.max(1, Math.min(parseInt(req.get("qpsLimit")), 1000)) : 30;
        int cacheTtlSec = parseInt(req.get("cacheTtlSec")) != null ? Math.max(0, Math.min(parseInt(req.get("cacheTtlSec")), 3600)) : 30;
        String ipAllowlist = normalizeAndValidateIpAllowlist(str(req.get("ipAllowlist")));
        int enabled = req.get("enabled") == null || Boolean.TRUE.equals(parseBool(req.get("enabled"))) ? 1 : 0;

        String tenantId = currentTenant(user);
        Long id = parseLong(req.get("id"));
        Date now = nowDate();

        // 校验 pathSlug 唯一性
        PublishedDataApi slugOwner = dataApiMapper.selectOne(new QueryWrapper<PublishedDataApi>()
                .eq("tenant_id", tenantId)
                .eq("path_slug", pathSlug)
                .last("LIMIT 1"));
        if (slugOwner != null && !Objects.equals(slugOwner.getId(), id)) {
            throw new BusinessException("A0400", "接口路径标识 [" + pathSlug + "] 已被占用，请更换 pathSlug");
        }

        PublishedDataApi entity;
        boolean isNew;
        String plaintextToken = null;
        if (id != null) {
            entity = requireDataApi(user, id);
            isNew = false;
        } else {
            entity = new PublishedDataApi();
            entity.setTenantId(tenantId);
            String apiCode = str(req.get("apiCode"));
            if (apiCode.isEmpty()) {
                apiCode = "api_" + Long.toHexString(clock.millis());
            }
            entity.setApiCode(truncate(apiCode, 64));
            plaintextToken = generateScopeToken();
            entity.setScopeTokenHash(sha256Hex(plaintextToken));
            entity.setTokenPrefix(plaintextToken.substring(0, Math.min(12, plaintextToken.length())));
            entity.setCallCount(0L);
            entity.setCreatedBy(user.getId());
            entity.setCreatedAt(now);
            isNew = true;
        }

        entity.setTitle(truncate(title, 160));
        entity.setDescription(str(req.get("description")));
        entity.setPathSlug(pathSlug);
        entity.setInstanceId(instanceId);
        entity.setDbName(dbName);
        entity.setParameterizedSql(parameterizedSql);
        entity.setParamsSchemaJson(toJson(normalizedParams));
        entity.setQpsLimit(qpsLimit);
        entity.setCacheTtlSec(cacheTtlSec);
        entity.setIpAllowlist(ipAllowlist);
        entity.setEnabled(enabled);
        entity.setUpdatedAt(now);

        if (isNew) {
            dataApiMapper.insert(entity);
        } else {
            dataApiMapper.updateById(entity);
            evictApiCacheForId(entity.getId());
        }

        // 自动同步该 Data API 的字段级血缘，便于爆炸半径评估感知下游接口
        try {
            List<ExtractedColumnEdge> apiEdges = extractColumnLineageFromSql(
                    sampleSql, dbType, dbName, "PUBLISHED_API", entity.getPathSlug());
            buildAndPersistLineageEdges(tenantId, instanceId, dbName,
                    String.valueOf(entity.getId()), apiEdges, activeRules, true);
        } catch (Exception ignored) {
        }

        Map<String, Object> out = toPublishedDataApiView(entity);
        if (plaintextToken != null) {
            out.put("plaintextToken", plaintextToken);
            out.put("tokenNotice", "请立即妥善保存该 Scope Token，系统仅存储其 SHA-256 摘要，关闭后无法再次查看明文");
        }
        return out;
    }

    public Map<String, Object> rotateDataApiToken(SysUser user, Long id) {
        requireUser(user);
        PublishedDataApi api = requireDataApi(user, id);
        String newToken = generateScopeToken();
        api.setScopeTokenHash(sha256Hex(newToken));
        api.setTokenPrefix(newToken.substring(0, Math.min(12, newToken.length())));
        api.setUpdatedAt(nowDate());
        dataApiMapper.updateById(api);
        evictApiCacheForId(api.getId());

        Map<String, Object> out = toPublishedDataApiView(api);
        out.put("plaintextToken", newToken);
        out.put("rotatedAt", api.getUpdatedAt());
        out.put("tokenNotice", "Scope Token 已轮换生效，旧令牌立即失效，请及时更新调用方配置");
        return out;
    }

    public Map<String, Object> invokePublishedDataApi(
            String pathSlug,
            String rawScopeToken,
            Map<String, Object> rawParams,
            String clientIp,
            SysUser optionalCaller) {
        if (pathSlug == null || !SAFE_SLUG.matcher(pathSlug.trim().toLowerCase(Locale.ROOT)).matches()) {
            throw new BusinessException("A0404", "数据服务接口不存在");
        }
        String normSlug = pathSlug.trim().toLowerCase(Locale.ROOT);
        PublishedDataApi api = dataApiMapper.selectOne(new QueryWrapper<PublishedDataApi>()
                .eq("path_slug", normSlug)
                .last("LIMIT 1"));
        if (api == null) {
            throw new BusinessException("A0404", "数据服务接口 [" + normSlug + "] 不存在");
        }
        if (!Integer.valueOf(1).equals(api.getEnabled())) {
            throw new BusinessException("A0403", "数据服务接口 [" + normSlug + "] 已停用");
        }

        // 1. 强制校验 SHA-256 Scope Token（常量时间比对防计时攻击）
        if (rawScopeToken == null || rawScopeToken.isBlank()) {
            throw new BusinessException("A0220", "缺少接口访问凭证（请通过 X-Pacer-Api-Token 或 Authorization: Bearer 传入 Scope Token）");
        }
        String suppliedHash = sha256Hex(rawScopeToken.trim());
        if (!MessageDigest.isEqual(
                suppliedHash.getBytes(StandardCharsets.UTF_8),
                nz(api.getScopeTokenHash()).getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException("A0301", "Scope Token 校验失败，拒绝调用数据服务接口");
        }

        // 2. IP CIDR 白名单校验
        if (api.getIpAllowlist() != null && !api.getIpAllowlist().isBlank()) {
            if (!isIpAllowedByCidrList(clientIp, api.getIpAllowlist())) {
                throw new BusinessException("A0403", "来源 IP [" + nz(clientIp) + "] 不在该数据服务接口的 CIDR 白名单范围内");
            }
        }

        // 3. 滑动窗口 QPS 限流校验（1 秒精确滑动窗口）
        int qpsLimit = api.getQpsLimit() != null && api.getQpsLimit() > 0 ? api.getQpsLimit() : 30;
        enforceSlidingWindowQps(api.getId(), qpsLimit);

        // 4. 校验并编译参数绑定（纯 PreparedStatement ? 占位，零字符串拼接 SQLi）
        List<Map<String, Object>> schemaDefs = parseListOfMaps(api.getParamsSchemaJson());
        Map<String, Map<String, Object>> defByName = new LinkedHashMap<>();
        for (Map<String, Object> fd : schemaDefs) {
            String n = str(fd.get("name"));
            if (!n.isEmpty()) defByName.put(n, fd);
        }

        UltimatePlatformService.CompiledPreparedSql compiled =
                UltimatePlatformService.compileNamedSqlToPrepared(api.getParameterizedSql());
        List<Object> boundValues = new ArrayList<>(compiled.paramNames().size());
        Map<String, Object> canonicalParams = new TreeMap<>();
        for (String pName : compiled.paramNames()) {
            Map<String, Object> fd = defByName.getOrDefault(pName, Map.of("name", pName, "type", "string", "required", true));
            Object rawVal = rawParams != null && rawParams.containsKey(pName) ? rawParams.get(pName) : fd.get("defaultValue");
            Object typed = UltimatePlatformService.validateAndConvertCardParam(fd, rawVal);
            boundValues.add(typed);
            canonicalParams.put(pName, typed);
        }

        SysUser budgetPrincipal = optionalCaller != null ? optionalCaller : SysUser.builder()
                .id(api.getCreatedBy() != null ? api.getCreatedBy() : 0L)
                .tenantId(normTenant(api.getTenantId()))
                .username("data_api:" + api.getApiCode())
                .role("API_CONSUMER")
                .status(1)
                .build();

        // 5. 命中 TTL 内存响应缓存
        int cacheTtlSec = api.getCacheTtlSec() != null ? Math.max(0, api.getCacheTtlSec()) : 0;
        String cacheKey = api.getId() + "|" + sha256Hex(toJson(canonicalParams));
        long nowMs = clock.millis();
        if (cacheTtlSec > 0) {
            CachedApiResponse cached = apiResponseCache.get(cacheKey);
            if (cached != null && cached.expiresAtMs() > nowMs) {
                if (sensitiveRowBudgetService != null && cached.rowCount() > 0) {
                    sensitiveRowBudgetService.checkAndConsume(budgetPrincipal, cached.sensitivityLevel(),
                            cached.rowCount(), api.getInstanceId(), api.getDbName());
                }
                incrementApiCallCount(api);
                Map<String, Object> hitOut = new LinkedHashMap<>(cached.payload());
                hitOut.put("cacheHit", true);
                hitOut.put("callCount", api.getCallCount());
                return hitOut;
            }
        }

        // 6. 执行参数化只读查询 + 强制 SqlMaskingResolver 脱敏 + SensitiveRowBudgetService 计费
        DbInstance inst = dbInstanceMapper.selectById(api.getInstanceId());
        if (inst == null) {
            throw new BusinessException("A0404", "接口绑定的底层数据库实例不存在");
        }
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        String dbName = requireSafeDbName(api.getDbName(), "目标数据库");
        String sampleForAst = buildSampleSqlForReadOnlyValidation(api.getParameterizedSql(), schemaDefs, SqlDialect.of(dbType));
        SqlQueryService.validateReadOnlySql(sampleForAst, false, dbType);

        List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                ? dataMaskingRuleService.listActiveRulesForInstance(inst.getId()) : Collections.emptyList();
        if (!activeRules.isEmpty()) {
            List<SqlMaskingResolver.SideChannelViolation> violations =
                    SqlMaskingResolver.detectSensitiveSideChannelViolations(sampleForAst, dbType, dbName, activeRules);
            if (!violations.isEmpty()) {
                throw new BusinessException("A0403", "安全拦截：接口查询涉及敏感列侧信道风险");
            }
        }

        long startMs = clock.millis();
        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> maskedColumns = new LinkedHashMap<>();
        List<SqlMaskingResolver.ResolvedMask> appliedMasks = new ArrayList<>();

        try (Connection conn = openReadPreferredConnection(inst, dbType, dbName, DEFAULT_TIMEOUT_SEC)) {
            boolean ro = false;
            try { conn.setReadOnly(true); ro = true; } catch (Exception ignored) {}
            try (PreparedStatement ps = conn.prepareStatement(compiled.jdbcSql())) {
                ps.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                ps.setMaxRows(MAX_API_ROWS);
                for (int i = 0; i < boundValues.size(); i++) {
                    bindPreparedParam(ps, i + 1, boundValues.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    extractAndMaskResultSet(rs, sampleForAst, dbType, dbName, activeRules,
                            columns, rows, maskedColumns, appliedMasks);
                }
            } finally {
                if (ro) {
                    try { conn.setReadOnly(false); } catch (Exception ignored) {}
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "数据服务接口执行失败：" + SqlQueryService.sanitizeDbError(ex));
        }

        String sensitivityLevel = SensitiveRowBudgetService.classifyFromResolvedMasks(appliedMasks);
        if (sensitiveRowBudgetService != null && !rows.isEmpty()) {
            sensitiveRowBudgetService.checkAndConsume(budgetPrincipal, sensitivityLevel, rows.size(), inst.getId(), dbName);
        }

        incrementApiCallCount(api);
        long durationMs = Math.max(1L, clock.millis() - startMs);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("apiId", api.getId());
        result.put("apiCode", api.getApiCode());
        result.put("pathSlug", api.getPathSlug());
        result.put("title", api.getTitle());
        result.put("preparedSql", compiled.jdbcSql());
        result.put("columns", columns);
        result.put("rows", rows);
        result.put("maskedColumns", maskedColumns);
        result.put("totalRows", rows.size());
        result.put("sensitivityLevel", sensitivityLevel);
        result.put("cacheHit", false);
        result.put("qpsLimit", qpsLimit);
        result.put("cacheTtlSec", cacheTtlSec);
        result.put("callCount", api.getCallCount());
        result.put("durationMs", durationMs);

        if (cacheTtlSec > 0) {
            apiResponseCache.put(cacheKey, new CachedApiResponse(
                    clock.millis() + cacheTtlSec * 1000L,
                    Collections.unmodifiableMap(new LinkedHashMap<>(result)),
                    sensitivityLevel,
                    rows.size()));
        }
        return result;
    }

    /**
     * 为已发布的数据服务接口生成标准 OpenAPI 3.0.3 JSON 规范文档
     */
    public Map<String, Object> generateDataApiOpenApiSpec(SysUser user, Long id) {
        requireUser(user);
        PublishedDataApi api = requireDataApi(user, id);
        List<Map<String, Object>> paramDefs = parseListOfMaps(api.getParamsSchemaJson());

        String invokePath = "/api/v1/nextgen-gov/data-apis/invoke/" + api.getPathSlug();
        List<Map<String, Object>> queryParameters = new ArrayList<>();
        Map<String, Object> bodyProperties = new LinkedHashMap<>();
        List<String> requiredProps = new ArrayList<>();

        for (Map<String, Object> p : paramDefs) {
            String name = str(p.get("name"));
            if (name.isEmpty()) continue;
            String rawType = str(p.get("type")).toLowerCase(Locale.ROOT);
            String oaType = switch (rawType) {
                case "number", "integer", "decimal" -> "number";
                default -> "string";
            };
            boolean required = p.get("required") == null || Boolean.parseBoolean(String.valueOf(p.get("required")));

            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", oaType);
            if ("date".equals(rawType)) schema.put("format", "date");
            if (p.get("options") instanceof List<?> opts && !opts.isEmpty()) {
                schema.put("enum", opts);
            }
            if (p.get("defaultValue") != null) {
                schema.put("default", p.get("defaultValue"));
            }

            Map<String, Object> qp = new LinkedHashMap<>();
            qp.put("name", name);
            qp.put("in", "query");
            qp.put("required", required);
            qp.put("description", str(p.get("label")).isEmpty() ? name : str(p.get("label")));
            qp.put("schema", schema);
            queryParameters.add(qp);

            bodyProperties.put(name, schema);
            if (required) requiredProps.add(name);
        }

        Map<String, Object> response200Schema = new LinkedHashMap<>();
        response200Schema.put("type", "object");
        response200Schema.put("properties", Map.of(
                "code", Map.of("type", "string", "example", "00000"),
                "data", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "columns", Map.of("type", "array", "items", Map.of("type", "string")),
                                "rows", Map.of("type", "array", "items", Map.of("type", "object")),
                                "maskedColumns", Map.of("type", "object"),
                                "totalRows", Map.of("type", "integer"),
                                "cacheHit", Map.of("type", "boolean")
                        )
                )
        ));

        Map<String, Object> responses = Map.of(
                "200", Map.of(
                        "description", "查询成功（已自动应用脱敏策略与敏感行配额校验）",
                        "content", Map.of("application/json", Map.of("schema", response200Schema))
                ),
                "401", Map.of("description", "Scope Token 缺失或无效"),
                "403", Map.of("description", "IP 不在白名单或触发敏感行安全策略拦截"),
                "429", Map.of("description", "超过 QPS 限流阈值")
        );

        Map<String, Object> getOp = new LinkedHashMap<>();
        getOp.put("summary", api.getTitle() + " (GET)");
        getOp.put("operationId", "get_" + api.getApiCode());
        getOp.put("description", nz(api.getDescription()));
        getOp.put("parameters", queryParameters);
        getOp.put("responses", responses);

        Map<String, Object> reqBodySchema = new LinkedHashMap<>();
        reqBodySchema.put("type", "object");
        reqBodySchema.put("properties", bodyProperties);
        if (!requiredProps.isEmpty()) reqBodySchema.put("required", requiredProps);

        Map<String, Object> postOp = new LinkedHashMap<>();
        postOp.put("summary", api.getTitle() + " (POST)");
        postOp.put("operationId", "post_" + api.getApiCode());
        postOp.put("description", nz(api.getDescription()));
        postOp.put("requestBody", Map.of(
                "required", !requiredProps.isEmpty(),
                "content", Map.of("application/json", Map.of("schema", reqBodySchema))
        ));
        postOp.put("responses", responses);

        Map<String, Object> securitySchemes = new LinkedHashMap<>();
        securitySchemes.put("PacerApiToken", Map.of(
                "type", "apiKey",
                "in", "header",
                "name", "X-Pacer-Api-Token",
                "description", "数据服务专属 Scope Token（也可通过 Authorization: Bearer 传入）"
        ));
        securitySchemes.put("BearerScopeAuth", Map.of(
                "type", "http",
                "scheme", "bearer"
        ));

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("openapi", "3.0.3");
        spec.put("info", Map.of(
                "title", api.getTitle(),
                "version", "1.0.0",
                "description", nz(api.getDescription()).isEmpty()
                        ? ("稳骥 Pacer 低代码受控脱敏数据接口（QPS 上限 " + api.getQpsLimit() + "，缓存 TTL " + api.getCacheTtlSec() + "s）")
                        : api.getDescription()
        ));
        spec.put("security", List.of(Map.of("PacerApiToken", List.of()), Map.of("BearerScopeAuth", List.of())));
        spec.put("paths", Map.of(invokePath, Map.of("get", getOp, "post", postOp)));
        spec.put("components", Map.of("securitySchemes", securitySchemes));
        return spec;
    }

    private void enforceSlidingWindowQps(Long apiId, int qpsLimit) {
        long now = clock.millis();
        long cutoff = now - 1000L;
        ArrayDeque<Long> window = apiRateWindows.computeIfAbsent(apiId, k -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst() <= cutoff) {
                window.pollFirst();
            }
            if (window.size() >= qpsLimit) {
                throw new BusinessException("A0429", "请求频率超限：当前数据服务接口 QPS 上限为 " + qpsLimit + " 次/秒，请稍后重试");
            }
            window.addLast(now);
        }
    }

    private void evictApiCacheForId(Long apiId) {
        if (apiId == null) return;
        String prefix = apiId + "|";
        synchronized (apiResponseCache) {
            apiResponseCache.keySet().removeIf(k -> k.startsWith(prefix));
        }
    }

    private void incrementApiCallCount(PublishedDataApi api) {
        api.setCallCount((api.getCallCount() != null ? api.getCallCount() : 0L) + 1L);
        api.setUpdatedAt(nowDate());
        dataApiMapper.updateById(api);
    }

    /**
     * 校验调用方 IP 是否命中逗号/分号分隔的 IP 或 CIDR 网段白名单（支持 IPv4 与 IPv6）
     */
    public static boolean isIpAllowedByCidrList(String clientIp, String allowlist) {
        if (allowlist == null || allowlist.isBlank() || "*".equals(allowlist.trim())) {
            return true;
        }
        if (clientIp == null || clientIp.isBlank()) {
            return false;
        }
        String cleanIp = clientIp.trim();
        if (cleanIp.contains(",")) {
            cleanIp = cleanIp.split(",")[0].trim();
        }
        InetAddress clientAddr;
        try {
            clientAddr = InetAddress.getByName(cleanIp);
        } catch (Exception ex) {
            return false;
        }
        byte[] clientBytes = clientAddr.getAddress();

        for (String rawEntry : allowlist.split("[,;\\s]+")) {
            String entry = rawEntry.trim();
            if (entry.isEmpty()) continue;
            if ("*".equals(entry) || "0.0.0.0/0".equals(entry) || "::/0".equals(entry)) {
                return true;
            }
            try {
                int slash = entry.indexOf('/');
                String networkStr = slash >= 0 ? entry.substring(0, slash) : entry;
                InetAddress netAddr = InetAddress.getByName(networkStr);
                byte[] netBytes = netAddr.getAddress();
                if (netBytes.length != clientBytes.length) continue;

                int prefixLen = slash >= 0 ? Integer.parseInt(entry.substring(slash + 1)) : (netBytes.length * 8);
                if (prefixLen < 0 || prefixLen > netBytes.length * 8) continue;

                int fullBytes = prefixLen / 8;
                int remBits = prefixLen % 8;
                boolean match = true;
                for (int i = 0; i < fullBytes; i++) {
                    if (clientBytes[i] != netBytes[i]) {
                        match = false;
                        break;
                    }
                }
                if (match && remBits > 0) {
                    int mask = 0xFF << (8 - remBits);
                    if ((clientBytes[fullBytes] & mask) != (netBytes[fullBytes] & mask)) {
                        match = false;
                    }
                }
                if (match) {
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private static String normalizeAndValidateIpAllowlist(String raw) {
        if (raw == null || raw.isBlank()) return "";
        List<String> valid = new ArrayList<>();
        for (String tok : raw.split("[,;\\s]+")) {
            String t = tok.trim();
            if (t.isEmpty()) continue;
            if ("*".equals(t)) {
                valid.add("*");
                continue;
            }
            int slash = t.indexOf('/');
            String host = slash >= 0 ? t.substring(0, slash) : t;
            try {
                InetAddress addr = InetAddress.getByName(host);
                if (slash >= 0) {
                    int prefix = Integer.parseInt(t.substring(slash + 1));
                    int maxBits = addr.getAddress().length * 8;
                    if (prefix < 0 || prefix > maxBits) {
                        throw new BusinessException("A0400", "IP CIDR 掩码位数超出范围：" + t);
                    }
                }
                valid.add(t);
            } catch (BusinessException be) {
                throw be;
            } catch (Exception ex) {
                throw new BusinessException("A0400", "非法 IP 或 CIDR 白名单条目：" + t);
            }
        }
        return String.join(",", valid);
    }

    // =========================================================================
    // 3. 数据库内核参数采集、跨实例对比与 CIS 安全/高并发基线体检
    // =========================================================================

    public Map<String, Object> captureDbParamsSnapshot(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定待采集内核参数的数据库实例 ID");
        }
        DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        String label = str(req.get("snapshotLabel"));
        if (label.isEmpty()) {
            label = inst.getName() + " 内核参数快照-" + clock.millis();
        }

        Map<String, String> variables = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (req.get("variablesOverride") instanceof Map<?, ?> overrideMap && !overrideMap.isEmpty()) {
            overrideMap.forEach((k, v) -> variables.put(String.valueOf(k).trim(), v != null ? String.valueOf(v).trim() : ""));
        } else {
            variables.putAll(queryLiveDbVariables(inst, dbType));
        }

        List<Map<String, Object>> violations = evaluateDbParamBaseline(dbType, variables);
        int complianceScore = computeBaselineComplianceScore(violations);
        Map<String, Integer> categorySummary = summarizeParamsByCategory(variables.keySet());

        DbParamBaselineSnapshot snapshot = DbParamBaselineSnapshot.builder()
                .tenantId(currentTenant(user))
                .instanceId(instanceId)
                .dbType(dbType)
                .snapshotLabel(truncate(label, 160))
                .variablesJson(toJson(variables))
                .baselineViolationsJson(toJson(violations))
                .capturedBy(user.getUsername())
                .createdAt(nowDate())
                .build();
        paramSnapshotMapper.insert(snapshot);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshot", toParamSnapshotView(snapshot, false));
        out.put("variableCount", variables.size());
        out.put("violations", violations);
        out.put("violationCount", violations.size());
        out.put("complianceScore", complianceScore);
        out.put("categorySummary", categorySummary);
        out.put("summary", "已采集 " + variables.size() + " 项内核参数，发现 " + violations.size()
                + " 项 CIS/高并发基线偏离，合规健康分 " + complianceScore + " 分");
        return out;
    }

    public List<Map<String, Object>> listDbParamSnapshots(SysUser user, Long instanceId) {
        requireUser(user);
        QueryWrapper<DbParamBaselineSnapshot> qw = new QueryWrapper<DbParamBaselineSnapshot>()
                .eq("tenant_id", currentTenant(user))
                .orderByDesc("created_at")
                .orderByDesc("id")
                .last("LIMIT 100");
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
            qw.eq("instance_id", instanceId);
        }
        List<DbParamBaselineSnapshot> rows = paramSnapshotMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (DbParamBaselineSnapshot s : rows) {
                out.add(toParamSnapshotView(s, false));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> compareDbParams(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long leftSnapshotId = parseLong(req.get("leftSnapshotId"));
        Long rightSnapshotId = parseLong(req.get("rightSnapshotId"));
        Long leftInstanceId = parseLong(req.get("leftInstanceId"));
        Long rightInstanceId = parseLong(req.get("rightInstanceId"));
        boolean onlyChanged = Boolean.TRUE.equals(parseBool(req.get("onlyChanged")));

        Map<String, String> leftVars;
        Map<String, String> rightVars;
        String leftDbType;
        String rightDbType;
        Map<String, Object> leftMeta = new LinkedHashMap<>();
        Map<String, Object> rightMeta = new LinkedHashMap<>();

        if (leftSnapshotId != null) {
            DbParamBaselineSnapshot s = requireParamSnapshot(user, leftSnapshotId);
            leftVars = parseStringMap(s.getVariablesJson());
            leftDbType = s.getDbType();
            leftMeta.put("snapshotId", s.getId());
            leftMeta.put("instanceId", s.getInstanceId());
            leftMeta.put("label", s.getSnapshotLabel());
            leftMeta.put("dbType", s.getDbType());
        } else if (leftInstanceId != null) {
            DbInstance inst = dbInstanceService.requireInstanceAccess(leftInstanceId, user);
            leftDbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
            leftVars = queryLiveDbVariables(inst, leftDbType);
            leftMeta.put("instanceId", inst.getId());
            leftMeta.put("label", inst.getName() + " (实时)");
            leftMeta.put("dbType", leftDbType);
        } else if (req.get("leftVariables") instanceof Map<?, ?> lm) {
            leftVars = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            lm.forEach((k, v) -> leftVars.put(String.valueOf(k), v != null ? String.valueOf(v) : ""));
            leftDbType = str(req.get("leftDbType")).isEmpty() ? "mysql" : str(req.get("leftDbType")).toLowerCase(Locale.ROOT);
            leftMeta.put("label", str(req.get("leftLabel")).isEmpty() ? "左侧基准" : str(req.get("leftLabel")));
            leftMeta.put("dbType", leftDbType);
        } else {
            throw new BusinessException("A0400", "请提供左侧对比源（leftSnapshotId 或 leftInstanceId）");
        }

        if (rightSnapshotId != null) {
            DbParamBaselineSnapshot s = requireParamSnapshot(user, rightSnapshotId);
            rightVars = parseStringMap(s.getVariablesJson());
            rightDbType = s.getDbType();
            rightMeta.put("snapshotId", s.getId());
            rightMeta.put("instanceId", s.getInstanceId());
            rightMeta.put("label", s.getSnapshotLabel());
            rightMeta.put("dbType", s.getDbType());
        } else if (rightInstanceId != null) {
            DbInstance inst = dbInstanceService.requireInstanceAccess(rightInstanceId, user);
            rightDbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
            rightVars = queryLiveDbVariables(inst, rightDbType);
            rightMeta.put("instanceId", inst.getId());
            rightMeta.put("label", inst.getName() + " (实时)");
            rightMeta.put("dbType", rightDbType);
        } else if (req.get("rightVariables") instanceof Map<?, ?> rm) {
            rightVars = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            rm.forEach((k, v) -> rightVars.put(String.valueOf(k), v != null ? String.valueOf(v) : ""));
            rightDbType = str(req.get("rightDbType")).isEmpty() ? leftDbType : str(req.get("rightDbType")).toLowerCase(Locale.ROOT);
            rightMeta.put("label", str(req.get("rightLabel")).isEmpty() ? "右侧目标" : str(req.get("rightLabel")));
            rightMeta.put("dbType", rightDbType);
        } else {
            throw new BusinessException("A0400", "请提供右侧对比源（rightSnapshotId 或 rightInstanceId）");
        }

        TreeSet<String> allKeys = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        allKeys.addAll(leftVars.keySet());
        allKeys.addAll(rightVars.keySet());

        List<Map<String, Object>> diffs = new ArrayList<>();
        Map<String, List<Map<String, Object>>> diffsByCategory = new LinkedHashMap<>();
        int changedCount = 0;
        int onlyInLeftCount = 0;
        int onlyInRightCount = 0;

        for (String key : allKeys) {
            String lv = leftVars.get(key);
            String rv = rightVars.get(key);
            boolean inLeft = leftVars.containsKey(key);
            boolean inRight = rightVars.containsKey(key);
            String diffType;
            if (inLeft && !inRight) {
                diffType = "ONLY_LEFT";
                onlyInLeftCount++;
            } else if (!inLeft && inRight) {
                diffType = "ONLY_RIGHT";
                onlyInRightCount++;
            } else if (!Objects.equals(lv, rv)) {
                diffType = "CHANGED";
                changedCount++;
            } else {
                diffType = "SAME";
            }

            if (onlyChanged && "SAME".equals(diffType)) {
                continue;
            }
            if (!"SAME".equals(diffType) || !onlyChanged) {
                String cat = classifyDbParamCategory(key);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("paramName", key);
                item.put("category", cat);
                item.put("leftValue", lv);
                item.put("rightValue", rv);
                item.put("diffType", diffType);
                if (!"SAME".equals(diffType)) {
                    diffs.add(item);
                    diffsByCategory.computeIfAbsent(cat, k -> new ArrayList<>()).add(item);
                }
            }
        }

        List<Map<String, Object>> leftViolations = evaluateDbParamBaseline(leftDbType, leftVars);
        List<Map<String, Object>> rightViolations = evaluateDbParamBaseline(rightDbType, rightVars);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("leftMeta", leftMeta);
        out.put("rightMeta", rightMeta);
        out.put("totalParams", allKeys.size());
        out.put("diffCount", diffs.size());
        out.put("changedCount", changedCount);
        out.put("onlyInLeftCount", onlyInLeftCount);
        out.put("onlyInRightCount", onlyInRightCount);
        out.put("diffs", diffs);
        out.put("diffsByCategory", diffsByCategory);
        out.put("leftViolations", leftViolations);
        out.put("rightViolations", rightViolations);
        out.put("leftComplianceScore", computeBaselineComplianceScore(leftViolations));
        out.put("rightComplianceScore", computeBaselineComplianceScore(rightViolations));
        out.put("summary", "内核参数对比完成：共比对 " + allKeys.size() + " 项，差异 " + diffs.size()
                + " 项（变更 " + changedCount + "、仅左侧 " + onlyInLeftCount + "、仅右侧 " + onlyInRightCount + "）");
        return out;
    }

    private Map<String, String> queryLiveDbVariables(DbInstance inst, String dbType) {
        Map<String, String> vars = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        String sql;
        if (isMysqlFamily(dbType)) {
            sql = "SHOW GLOBAL VARIABLES";
        } else if (isPostgresFamily(dbType)) {
            sql = "SELECT name, setting FROM pg_settings";
        } else if ("oracle".equals(dbType) || "dameng".equals(dbType)) {
            sql = "SELECT NAME, VALUE FROM V$PARAMETER";
        } else {
            throw new BusinessException("A0400", "当前数据库引擎 [" + dbType + "] 暂不支持在线内核参数采集");
        }
        try (Connection conn = openReadPreferredConnection(inst, dbType, inst.getDatabaseName(), DEFAULT_TIMEOUT_SEC);
             Statement st = conn.createStatement()) {
            st.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    String k = rs.getString(1);
                    String v = rs.getString(2);
                    if (k != null && !k.isBlank()) {
                        vars.put(k.trim(), v != null ? v.trim() : "");
                    }
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "采集数据库内核参数失败：" + SqlQueryService.sanitizeDbError(ex));
        }
        return vars;
    }

    /**
     * 纯函数 CIS 安全与高并发可靠性基线评估器
     */
    public static List<Map<String, Object>> evaluateDbParamBaseline(String dbType, Map<String, String> variables) {
        if (variables == null || variables.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, String> lowerVars = new HashMap<>();
        variables.forEach((k, v) -> {
            if (k != null) lowerVars.put(k.trim().toLowerCase(Locale.ROOT), v != null ? v.trim() : "");
        });

        String type = dbType != null ? dbType.trim().toLowerCase(Locale.ROOT) : "mysql";
        List<Map<String, Object>> violations = new ArrayList<>();

        if (isMysqlFamily(type)) {
            String localInfile = lowerVars.get("local_infile");
            if (localInfile != null && !("off".equalsIgnoreCase(localInfile) || "0".equals(localInfile) || "false".equalsIgnoreCase(localInfile))) {
                violations.add(paramViolation("CIS_LOCAL_INFILE", "SECURITY", "HIGH", "local_infile",
                        localInfile, "OFF", "开启 local_infile 允许客户端任意本地文件读取，存在高危安全风险"));
            }
            String syncBinlog = lowerVars.get("sync_binlog");
            if (syncBinlog != null && !"1".equals(syncBinlog)) {
                violations.add(paramViolation("DURABILITY_SYNC_BINLOG", "DURABILITY_REPLICATION", "HIGH", "sync_binlog",
                        syncBinlog, "1", "生产核心库建议设置 sync_binlog=1，防止主库宕机丢失已提交事务 Binlog"));
            }
            String flushTrx = lowerVars.get("innodb_flush_log_at_trx_commit");
            if (flushTrx != null && !"1".equals(flushTrx)) {
                violations.add(paramViolation("DURABILITY_INNODB_FLUSH", "DURABILITY_REPLICATION", "HIGH",
                        "innodb_flush_log_at_trx_commit", flushTrx, "1",
                        "非 1 配置在操作系统崩溃时可能丢失最近 1 秒已提交事务，不符合强一致 ACID 基线"));
            }
            String charset = lowerVars.get("character_set_server");
            if (charset != null && !charset.toLowerCase(Locale.ROOT).startsWith("utf8mb4")) {
                violations.add(paramViolation("CHARSET_UTF8MB4", "CHARSET_SQL_MODE", "MEDIUM",
                        "character_set_server", charset, "utf8mb4",
                        "建议使用 utf8mb4 字符集避免四字节汉字或表情符号截断异常"));
            }
            String maxConn = lowerVars.get("max_connections");
            if (maxConn != null) {
                try {
                    long mc = Long.parseLong(maxConn);
                    if (mc < 100) {
                        violations.add(paramViolation("CONCURRENCY_MAX_CONN_LOW", "CONCURRENCY_MEMORY", "MEDIUM",
                                "max_connections", maxConn, "200~2000", "最大连接数过低，高并发峰值易触发 Too many connections"));
                    } else if (mc > 5000) {
                        violations.add(paramViolation("CONCURRENCY_MAX_CONN_HIGH", "CONCURRENCY_MEMORY", "MEDIUM",
                                "max_connections", maxConn, "<= 5000", "最大连接数过高，连接风暴时可能导致内存 OOM 与上下文切换抖动"));
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            String sqlMode = lowerVars.get("sql_mode");
            if (sqlMode != null && !sqlMode.toUpperCase(Locale.ROOT).contains("STRICT_TRANS_TABLES")
                    && !sqlMode.toUpperCase(Locale.ROOT).contains("STRICT_ALL_TABLES")) {
                violations.add(paramViolation("SQL_MODE_STRICT", "CHARSET_SQL_MODE", "MEDIUM",
                        "sql_mode", sqlMode, "STRICT_TRANS_TABLES", "未开启严格模式可能导致越界值静默截断写入"));
            }
            String reqTls = lowerVars.get("require_secure_transport");
            if (reqTls != null && ("off".equalsIgnoreCase(reqTls) || "0".equals(reqTls))) {
                violations.add(paramViolation("CIS_TLS_TRANSPORT", "SECURITY", "MEDIUM",
                        "require_secure_transport", reqTls, "ON", "建议开启强制加密链路防止凭据与业务数据明文传输"));
            }
        } else if (isPostgresFamily(type)) {
            String fsync = lowerVars.get("fsync");
            if (fsync != null && !"on".equalsIgnoreCase(fsync)) {
                violations.add(paramViolation("CIS_PG_FSYNC", "DURABILITY_REPLICATION", "CRITICAL",
                        "fsync", fsync, "on", "关闭 fsync 将在系统异常掉电时造成不可逆的数据页损坏"));
            }
            String fpw = lowerVars.get("full_page_writes");
            if (fpw != null && !"on".equalsIgnoreCase(fpw)) {
                violations.add(paramViolation("PG_FULL_PAGE_WRITES", "DURABILITY_REPLICATION", "HIGH",
                        "full_page_writes", fpw, "on", "关闭 full_page_writes 存在部分页写撕裂恢复失败风险"));
            }
            String pwdEnc = lowerVars.get("password_encryption");
            if (pwdEnc != null && !"scram-sha-256".equalsIgnoreCase(pwdEnc)) {
                violations.add(paramViolation("CIS_PG_SCRAM", "SECURITY", "HIGH",
                        "password_encryption", pwdEnc, "scram-sha-256", "建议升级口令认证算法至 scram-sha-256 淘汰弱哈希"));
            }
            String ssl = lowerVars.get("ssl");
            if (ssl != null && !"on".equalsIgnoreCase(ssl)) {
                violations.add(paramViolation("CIS_PG_SSL", "SECURITY", "MEDIUM",
                        "ssl", ssl, "on", "建议开启 TLS 传输加密保护数据库连接通道"));
            }
            String maxConn = lowerVars.get("max_connections");
            if (maxConn != null) {
                try {
                    long mc = Long.parseLong(maxConn);
                    if (mc < 50 || mc > 2000) {
                        violations.add(paramViolation("PG_MAX_CONNECTIONS", "CONCURRENCY_MEMORY", "MEDIUM",
                                "max_connections", maxConn, "100~1000", "建议结合连接池将 max_connections 保持在合理区间"));
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        } else if ("oracle".equals(type) || "dameng".equals(type)) {
            String auditTrail = lowerVars.get("audit_trail");
            if (auditTrail != null && "none".equalsIgnoreCase(auditTrail)) {
                violations.add(paramViolation("CIS_ORA_AUDIT", "LOGGING_AUDIT", "HIGH",
                        "audit_trail", auditTrail, "DB,EXTENDED", "建议开启数据库原生审计追踪高危 DDL 与越权访问"));
            }
            String caseSens = lowerVars.get("sec_case_sensitive_logon");
            if (caseSens != null && "false".equalsIgnoreCase(caseSens)) {
                violations.add(paramViolation("CIS_ORA_CASE_LOGON", "SECURITY", "MEDIUM",
                        "sec_case_sensitive_logon", caseSens, "TRUE", "建议开启口令大小写敏感校验提升防暴力破解强度"));
            }
        }

        return violations;
    }

    public static String classifyDbParamCategory(String paramName) {
        if (paramName == null) return "GENERAL";
        String p = paramName.toLowerCase(Locale.ROOT);
        if (p.contains("ssl") || p.contains("tls") || p.contains("infile") || p.contains("password")
                || p.contains("auth") || p.contains("secure") || p.contains("sec_")) {
            return "SECURITY";
        }
        if (p.contains("binlog") || p.contains("flush") || p.contains("fsync") || p.contains("wal")
                || p.contains("sync") || p.contains("repl") || p.contains("full_page")) {
            return "DURABILITY_REPLICATION";
        }
        if (p.contains("conn") || p.contains("buffer") || p.contains("memory") || p.contains("cache")
                || p.contains("thread") || p.contains("pool") || p.contains("work_mem") || p.contains("processes")) {
            return "CONCURRENCY_MEMORY";
        }
        if (p.contains("char") || p.contains("collat") || p.contains("sql_mode") || p.contains("timezone")) {
            return "CHARSET_SQL_MODE";
        }
        if (p.contains("log") || p.contains("audit") || p.contains("slow")) {
            return "LOGGING_AUDIT";
        }
        return "GENERAL";
    }

    private static Map<String, Object> paramViolation(String ruleCode, String category, String severity,
                                                      String paramName, String actual, String recommended, String advice) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ruleCode", ruleCode);
        v.put("category", category);
        v.put("severity", severity);
        v.put("paramName", paramName);
        v.put("actualValue", actual);
        v.put("recommendedValue", recommended);
        v.put("advice", advice);
        return v;
    }

    private static int computeBaselineComplianceScore(List<Map<String, Object>> violations) {
        int score = 100;
        for (Map<String, Object> v : violations) {
            String sev = str(v.get("severity")).toUpperCase(Locale.ROOT);
            score -= switch (sev) {
                case "CRITICAL" -> 30;
                case "HIGH" -> 15;
                case "MEDIUM" -> 8;
                default -> 3;
            };
        }
        return Math.max(0, score);
    }

    private static Map<String, Integer> summarizeParamsByCategory(Collection<String> keys) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (String k : keys) {
            out.merge(classifyDbParamCategory(k), 1, Integer::sum);
        }
        return out;
    }

    // =========================================================================
    // 4. SQL 数据质量断言与变更后业务不变量套件
    // =========================================================================

    public List<Map<String, Object>> listQualityAssertions(SysUser user, Long instanceId, String suiteName, Boolean onlyTicketBound) {
        requireUser(user);
        QueryWrapper<SqlQualityAssertion> qw = new QueryWrapper<SqlQualityAssertion>()
                .eq("tenant_id", currentTenant(user))
                .orderByAsc("suite_name")
                .orderByAsc("id")
                .last("LIMIT 300");
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
            qw.eq("instance_id", instanceId);
        }
        if (suiteName != null && !suiteName.isBlank()) {
            qw.eq("suite_name", suiteName.trim());
        }
        if (Boolean.TRUE.equals(onlyTicketBound)) {
            qw.eq("bind_to_ticket_execution", 1);
        }
        List<SqlQualityAssertion> rows = qualityAssertionMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (SqlQualityAssertion a : rows) {
                out.add(toQualityAssertionView(a));
            }
        }
        return out;
    }

    public Map<String, Object> saveQualityAssertion(SysUser user, Map<String, Object> req) {
        requireUser(user);
        String suiteName = str(req.get("suiteName"));
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        String targetTable = str(req.get("targetTable"));
        if (!targetTable.isEmpty()) validateSafeIdentifier(targetTable, "目标表名");
        String assertionType = normalizeAssertionType(str(req.get("assertionType")));
        String assertionSql = req.get("assertionSql") != null ? String.valueOf(req.get("assertionSql")).trim() : "";
        String expectedValue = str(req.get("expectedValue"));
        String severity = normalizeAssertionSeverity(str(req.get("severity")));
        int bindToTicket = Boolean.TRUE.equals(parseBool(req.get("bindToTicketExecution"))) ? 1 : 0;
        int enabled = req.get("enabled") == null || Boolean.TRUE.equals(parseBool(req.get("enabled"))) ? 1 : 0;

        if (suiteName.isEmpty()) throw new BusinessException("A0400", "断言套件名称 suiteName 不能为空");
        if (instanceId == null) throw new BusinessException("A0400", "必须指定目标数据库实例 ID");
        if (assertionSql.isEmpty()) throw new BusinessException("A0400", "质量断言 SQL 不能为空");
        if (("SCALAR_EQUALS".equals(assertionType) || "ROW_COUNT_MATCH".equals(assertionType)) && expectedValue.isEmpty()) {
            throw new BusinessException("A0400", assertionType + " 类型断言必须指定期望值 expectedValue");
        }
        if ("ROW_COUNT_MATCH".equals(assertionType)) {
            try {
                if (Long.parseLong(expectedValue) < 0) {
                    throw new BusinessException("A0400", "ROW_COUNT_MATCH 期望行数不能为负数");
                }
            } catch (NumberFormatException ex) {
                throw new BusinessException("A0400", "ROW_COUNT_MATCH 期望值必须为非负整数");
            }
        }

        DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        SqlQueryService.validateReadOnlySql(assertionSql, false, dbType);

        Long id = parseLong(req.get("id"));
        SqlQualityAssertion entity;
        boolean isNew;
        if (id != null) {
            entity = requireQualityAssertion(user, id);
            isNew = false;
        } else {
            entity = new SqlQualityAssertion();
            entity.setTenantId(currentTenant(user));
            entity.setCreatedBy(user.getId());
            entity.setCreatedAt(nowDate());
            isNew = true;
        }

        entity.setSuiteName(truncate(suiteName, 128));
        entity.setInstanceId(instanceId);
        entity.setDbName(dbName);
        entity.setTargetTable(targetTable.isEmpty() ? null : targetTable);
        entity.setAssertionType(assertionType);
        entity.setAssertionSql(assertionSql);
        entity.setExpectedValue(expectedValue.isEmpty() ? null : truncate(expectedValue, 255));
        entity.setSeverity(severity);
        entity.setBindToTicketExecution(bindToTicket);
        entity.setEnabled(enabled);

        if (isNew) {
            qualityAssertionMapper.insert(entity);
        } else {
            qualityAssertionMapper.updateById(entity);
        }
        return toQualityAssertionView(entity);
    }

    public Map<String, Object> runQualityAssertionSuite(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long instanceId = parseLong(req.get("instanceId"));
        String suiteName = str(req.get("suiteName"));
        boolean onlyTicketBound = Boolean.TRUE.equals(parseBool(req.get("onlyTicketBound")));
        List<Long> assertionIds = parseLongList(req.get("assertionIds"));

        QueryWrapper<SqlQualityAssertion> qw = new QueryWrapper<SqlQualityAssertion>()
                .eq("tenant_id", currentTenant(user))
                .eq("enabled", 1)
                .orderByAsc("id");
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
            qw.eq("instance_id", instanceId);
        }
        if (!suiteName.isEmpty()) qw.eq("suite_name", suiteName);
        if (onlyTicketBound) qw.eq("bind_to_ticket_execution", 1);
        if (!assertionIds.isEmpty()) qw.in("id", assertionIds);

        List<SqlQualityAssertion> assertions = qualityAssertionMapper.selectList(qw);
        if (assertions == null || assertions.isEmpty()) {
            throw new BusinessException("A0404", "未找到可执行的已启用 SQL 质量断言规则");
        }

        int passedCount = 0;
        int failedCount = 0;
        int errorCount = 0;
        int blockerFailedCount = 0;
        List<Map<String, Object>> results = new ArrayList<>(assertions.size());

        for (SqlQualityAssertion rule : assertions) {
            DbInstance inst = dbInstanceService.requireInstanceAccess(rule.getInstanceId(), user);
            String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
            String dbName = requireSafeDbName(rule.getDbName(), "目标数据库");

            long startMs = clock.millis();
            String status;
            String detail;
            long observedRows = 0L;
            Object firstScalar = null;

            try {
                SqlQueryService.validateReadOnlySql(rule.getAssertionSql(), false, dbType);
                try (Connection conn = openReadPreferredConnection(inst, dbType, dbName, DEFAULT_TIMEOUT_SEC)) {
                    try { conn.setReadOnly(true); } catch (Exception ignored) {}
                    try (Statement st = conn.createStatement()) {
                        st.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                        st.setMaxRows(10_000);
                        try (ResultSet rs = st.executeQuery(rule.getAssertionSql())) {
                            while (rs.next()) {
                                if (observedRows == 0L) {
                                    firstScalar = rs.getObject(1);
                                }
                                observedRows++;
                            }
                        }
                    }
                }
                AssertionEvalOutcome eval = evaluateAssertionOutcome(
                        rule.getAssertionType(), rule.getExpectedValue(), observedRows, firstScalar);
                status = eval.passed() ? "PASSED" : "FAILED";
                detail = eval.detail();
            } catch (Exception ex) {
                status = "ERROR";
                detail = "执行异常：" + SqlQueryService.sanitizeDbError(ex);
            }

            if ("PASSED".equals(status)) {
                passedCount++;
            } else {
                if ("ERROR".equals(status)) errorCount++;
                else failedCount++;
                if ("BLOCKER".equalsIgnoreCase(rule.getSeverity())) {
                    blockerFailedCount++;
                }
            }

            rule.setLastStatus(status);
            rule.setLastDetail(truncate(detail, 1000));
            rule.setLastRunAt(nowDate());
            qualityAssertionMapper.updateById(rule);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rule.getId());
            item.put("suiteName", rule.getSuiteName());
            item.put("targetTable", rule.getTargetTable());
            item.put("assertionType", rule.getAssertionType());
            item.put("severity", rule.getSeverity());
            item.put("expectedValue", rule.getExpectedValue());
            item.put("observedRows", observedRows);
            item.put("observedScalar", firstScalar != null ? String.valueOf(firstScalar) : null);
            item.put("status", status);
            item.put("blockerViolation", !"PASSED".equals(status) && "BLOCKER".equalsIgnoreCase(rule.getSeverity()));
            item.put("detail", detail);
            item.put("durationMs", Math.max(1L, clock.millis() - startMs));
            results.add(item);
        }

        boolean blockerPassed = blockerFailedCount == 0;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("suiteName", suiteName);
        out.put("totalAssertions", assertions.size());
        out.put("passedCount", passedCount);
        out.put("failedCount", failedCount);
        out.put("errorCount", errorCount);
        out.put("blockerFailedCount", blockerFailedCount);
        out.put("blockerPassed", blockerPassed);
        out.put("gateDecision", blockerPassed ? "PASS" : "BLOCK");
        out.put("results", results);
        out.put("summary", blockerPassed
                ? "质量断言套件校验通过（通过 " + passedCount + "/" + assertions.size() + "，零 BLOCKER 阻断）"
                : "质量断言触发 BLOCKER 阻断：共 " + blockerFailedCount + " 项阻断级不变量校验未通过，建议立即核查或回滚");
        return out;
    }

    public record AssertionEvalOutcome(boolean passed, String detail) {
    }

    public static AssertionEvalOutcome evaluateAssertionOutcome(
            String assertionType, String expectedValue, long rowCount, Object firstScalar) {
        String type = normalizeAssertionType(assertionType);
        return switch (type) {
            case "ZERO_ROWS" -> rowCount == 0L
                    ? new AssertionEvalOutcome(true, "返回 0 行违规记录，满足 ZERO_ROWS 不变量")
                    : new AssertionEvalOutcome(false, "检出 " + rowCount + " 行异常记录（预期 0 行）");
            case "SCALAR_EQUALS" -> {
                if (rowCount == 0L) {
                    yield new AssertionEvalOutcome(false, "结果集为空，无法匹配期望标量 [" + expectedValue + "]");
                }
                String actualStr = firstScalar == null ? "NULL" : String.valueOf(firstScalar).trim();
                String expStr = expectedValue != null ? expectedValue.trim() : "";
                boolean eq = actualStr.equals(expStr);
                if (!eq && NUMBER_PATTERN.matcher(actualStr).matches() && NUMBER_PATTERN.matcher(expStr).matches()) {
                    try {
                        eq = new BigDecimal(actualStr).compareTo(new BigDecimal(expStr)) == 0;
                    } catch (Exception ignored) {
                    }
                }
                yield eq
                        ? new AssertionEvalOutcome(true, "标量结果 [" + actualStr + "] 精确匹配期望值 [" + expStr + "]")
                        : new AssertionEvalOutcome(false, "标量结果 [" + actualStr + "] 与期望值 [" + expStr + "] 不一致");
            }
            case "NON_NEGATIVE" -> {
                if (rowCount == 0L || firstScalar == null) {
                    yield new AssertionEvalOutcome(false, "未返回有效数值标量，无法校验非负不变量");
                }
                String s = String.valueOf(firstScalar).trim();
                try {
                    BigDecimal val = new BigDecimal(s);
                    boolean ok = val.compareTo(BigDecimal.ZERO) >= 0;
                    yield ok
                            ? new AssertionEvalOutcome(true, "数值 [" + val.toPlainString() + "] >= 0，满足非负约束")
                            : new AssertionEvalOutcome(false, "检出非法负值 [" + val.toPlainString() + "]，违反非负不变量");
                } catch (NumberFormatException ex) {
                    yield new AssertionEvalOutcome(false, "返回值 [" + s + "] 非合法数字，无法评估 NON_NEGATIVE");
                }
            }
            case "ROW_COUNT_MATCH" -> {
                long exp = Long.parseLong(expectedValue.trim());
                yield rowCount == exp
                        ? new AssertionEvalOutcome(true, "实际返回行数 " + rowCount + " 精确匹配期望值 " + exp)
                        : new AssertionEvalOutcome(false, "实际返回行数 " + rowCount + " 与期望行数 " + exp + " 不符");
            }
            default -> new AssertionEvalOutcome(false, "不支持的断言类型：" + type);
        };
    }

    // =========================================================================
    // 5. 外键闭包参照完整 + 确定性 HMAC 一致脱敏子集导出
    // =========================================================================

    public record FkEdge(String parentTable, String parentColumn, String childTable, String childColumn, String fkName) {
    }

    public record TopologicalSortResult(List<String> order, List<FkEdge> deferredCyclicFks) {
    }

    /**
     * Kahn 拓扑排序（父表优先于子表）；检测并优雅分离循环外键至 deferredCyclicFks
     */
    public static TopologicalSortResult kahnTopologicalSortTables(Collection<String> tables, List<FkEdge> fkEdges) {
        LinkedHashMap<String, String> canonicalByLower = new LinkedHashMap<>();
        for (String t : tables) {
            if (t != null && !t.isBlank()) {
                canonicalByLower.putIfAbsent(t.toLowerCase(Locale.ROOT), t);
            }
        }
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, Set<String>> childrenOf = new HashMap<>();
        for (String k : canonicalByLower.keySet()) {
            inDegree.put(k, 0);
            childrenOf.put(k, new LinkedHashSet<>());
        }

        List<FkEdge> selfOrActiveEdges = new ArrayList<>();
        List<FkEdge> deferred = new ArrayList<>();
        Set<String> seenPairs = new HashSet<>();

        if (fkEdges != null) {
            for (FkEdge e : fkEdges) {
                if (e == null) continue;
                String p = e.parentTable().toLowerCase(Locale.ROOT);
                String c = e.childTable().toLowerCase(Locale.ROOT);
                if (!canonicalByLower.containsKey(p) || !canonicalByLower.containsKey(c)) continue;
                if (p.equals(c)) {
                    deferred.add(e);
                    continue;
                }
                selfOrActiveEdges.add(e);
                if (seenPairs.add(p + "->" + c)) {
                    childrenOf.get(p).add(c);
                    inDegree.merge(c, 1, Integer::sum);
                }
            }
        }

        PriorityQueue<String> ready = new PriorityQueue<>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) ready.add(e.getKey());
        }

        List<String> order = new ArrayList<>(canonicalByLower.size());
        Set<String> placed = new HashSet<>();
        while (!ready.isEmpty()) {
            String curr = ready.poll();
            order.add(canonicalByLower.get(curr));
            placed.add(curr);
            for (String child : childrenOf.getOrDefault(curr, Collections.emptySet())) {
                int nextDeg = inDegree.get(child) - 1;
                inDegree.put(child, nextDeg);
                if (nextDeg == 0) {
                    ready.add(child);
                }
            }
        }

        // 若存在外键环路，将剩余表按字典序追加并把环内涉及未放置父表的 FK 归入延迟 ALTER TABLE 列表
        if (order.size() < canonicalByLower.size()) {
            List<String> remaining = new ArrayList<>();
            for (String k : canonicalByLower.keySet()) {
                if (!placed.contains(k)) remaining.add(k);
            }
            Collections.sort(remaining);
            Map<String, Integer> positionMap = new HashMap<>();
            for (int i = 0; i < order.size(); i++) positionMap.put(order.get(i).toLowerCase(Locale.ROOT), i);
            for (String rem : remaining) {
                positionMap.put(rem, order.size());
                order.add(canonicalByLower.get(rem));
            }
            for (FkEdge e : selfOrActiveEdges) {
                int pIdx = positionMap.getOrDefault(e.parentTable().toLowerCase(Locale.ROOT), 0);
                int cIdx = positionMap.getOrDefault(e.childTable().toLowerCase(Locale.ROOT), 0);
                if (pIdx >= cIdx) {
                    deferred.add(e);
                }
            }
        }
        return new TopologicalSortResult(order, deferred);
    }

    /**
     * 确定性 HMAC-SHA256 格式保留脱敏：相同 (rawValue, ruleType, secretKey, domainTag) 永远映射到同一脱敏值，
     * 确保跨表关联外键（如 user_phone / customer_code / id_card）脱敏后依然能够 100% 精准 JOIN。
     */
    public static Object deterministicHmacMask(Object rawVal, String ruleType, String secretKey, String domainTag) {
        if (rawVal == null) return null;
        String rawStr = String.valueOf(rawVal);
        if (rawStr.isEmpty()) return "";

        byte[] mac = computeHmacSha256(
                (secretKey == null || secretKey.isEmpty() ? "pacer-subset-default-hmac" : secretKey),
                nz(domainTag) + "|" + nz(ruleType).toUpperCase(Locale.ROOT) + "|" + rawStr);

        String type = ruleType != null ? ruleType.trim().toUpperCase(Locale.ROOT) : "FULL";
        if (rawVal instanceof Number && ("NUMERIC_FK".equals(type) || "ID".equals(type))) {
            long val = Math.abs(ByteBuffer.wrap(mac, 0, 8).getLong()) % 899_999_999L + 100_000_000L;
            return val;
        }
        return switch (type) {
            case "PHONE" -> "138" + hmacDigits(mac, 8);
            case "EMAIL" -> "u_" + toHex(mac).substring(0, 10) + "@masked.local";
            case "ID_CARD" -> "11010119900101" + hmacDigits(mac, 4);
            case "BANK_CARD" -> "622202" + hmacDigits(mac, 10);
            case "NAME" -> "用户_" + toHex(mac).substring(0, 6);
            case "ADDRESS" -> "脱敏地址_" + toHex(mac).substring(0, 8);
            case "NUMERIC_FK" -> String.valueOf(Math.abs(ByteBuffer.wrap(mac, 0, 8).getLong()) % 899_999_999L + 100_000_000L);
            default -> "MSK_" + toHex(mac).substring(0, 12);
        };
    }

    public Map<String, Object> exportMaskedReferentialSubset(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        String rootTable = str(req.get("rootTable"));
        validateSafeIdentifier(rootTable, "根表名");
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定目标数据库实例 ID");
        }

        DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        SqlDialect dialect = SqlDialect.of(dbType);

        String filterCondition = str(req.get("filterCondition"));
        if (filterCondition.isEmpty()) filterCondition = str(req.get("whereClause"));
        String safeFilter = "";
        if (!filterCondition.isEmpty()) {
            safeFilter = DataArchivingService.validateFilterCondition(filterCondition, dbType);
        }

        int maxRootRows = parseInt(req.get("maxRootRows")) != null
                ? Math.max(1, Math.min(parseInt(req.get("maxRootRows")), MAX_SUBSET_ROOT_ROWS)) : 100;
        int maxDepth = parseInt(req.get("maxDepth")) != null
                ? Math.max(1, Math.min(parseInt(req.get("maxDepth")), 5)) : 3;
        boolean includeParents = !Boolean.FALSE.equals(parseBool(req.get("includeParents")));
        boolean includeChildren = !Boolean.FALSE.equals(parseBool(req.get("includeChildren")));
        boolean includeDropTable = !Boolean.FALSE.equals(parseBool(req.get("includeDropTable")));
        String hmacSecret = str(req.get("hmacSalt")).isEmpty()
                ? ("pacer_subset:" + currentTenant(user) + ":" + instanceId + ":" + dbName)
                : str(req.get("hmacSalt"));

        List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                ? dataMaskingRuleService.listActiveRulesForInstance(instanceId) : Collections.emptyList();

        Map<String, List<String>> tableColumns = new LinkedHashMap<>();
        Map<String, List<String>> tablePrimaryKeys = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> tableRows = new LinkedHashMap<>();
        Map<String, Set<String>> tableRowDedupKeys = new LinkedHashMap<>();
        List<FkEdge> discoveredFks = new ArrayList<>();
        Set<String> fkDedup = new HashSet<>();
        Map<String, String> tableCreateDdls = new LinkedHashMap<>();

        try (Connection conn = openReadPreferredConnection(inst, dbType, dbName, 30)) {
            try { conn.setReadOnly(true); } catch (Exception ignored) {}
            DatabaseMetaData md = conn.getMetaData();
            String catalog = (dialect == SqlDialect.MYSQL) ? dbName : conn.getCatalog();
            String schema = (dialect == SqlDialect.MYSQL) ? null : dbName;

            // 1. 拉取根表种子行
            List<String> rootCols = loadColumnsSafe(md, catalog, schema, rootTable);
            if (rootCols.isEmpty()) {
                throw new BusinessException("A0404", "目标库中未找到表 [" + rootTable + "] 或列元数据不可用");
            }
            tableColumns.put(rootTable, rootCols);
            tablePrimaryKeys.put(rootTable, loadPrimaryKeysSafe(md, catalog, schema, rootTable));
            String rootSelect = "SELECT " + joinQuoted(dialect, rootCols) + " FROM " + dialect.quoteIdentifier(rootTable)
                    + (safeFilter.isEmpty() ? "" : (" WHERE " + safeFilter))
                    + (dialect == SqlDialect.ORACLE ? (" FETCH FIRST " + maxRootRows + " ROWS ONLY") : (" LIMIT " + maxRootRows));
            List<Map<String, Object>> rootData = fetchRawRows(conn, rootSelect, Collections.emptyList(), rootCols, maxRootRows);
            appendDedupRows(rootTable, rootData, tablePrimaryKeys.get(rootTable), tableRows, tableRowDedupKeys);

            // 2. BFS 迭代探索外键闭包并拉取匹配父表/子表行
            Deque<String> frontier = new ArrayDeque<>();
            Set<String> exploredMeta = new HashSet<>();
            frontier.add(rootTable);

            for (int depth = 0; depth < maxDepth && !frontier.isEmpty(); depth++) {
                int levelSize = frontier.size();
                for (int s = 0; s < levelSize; s++) {
                    String currentTbl = frontier.poll();
                    if (currentTbl == null) continue;
                    boolean firstVisit = exploredMeta.add(currentTbl.toLowerCase(Locale.ROOT));
                    List<Map<String, Object>> currRows = tableRows.getOrDefault(currentTbl, Collections.emptyList());

                    // 2a. 上游父表（getImportedKeys）
                    if (includeParents && firstVisit) {
                        for (FkEdge fk : discoverImportedFks(md, catalog, schema, currentTbl)) {
                            if (fkDedup.add(fkKey(fk))) discoveredFks.add(fk);
                            List<Object> fkVals = collectDistinctColumnValues(currRows, fk.childColumn(), 500);
                            if (!fkVals.isEmpty()) {
                                List<String> pCols = tableColumns.computeIfAbsent(fk.parentTable(),
                                        t -> loadColumnsSafe(md, catalog, schema, t));
                                if (!pCols.isEmpty()) {
                                    tablePrimaryKeys.computeIfAbsent(fk.parentTable(),
                                            t -> loadPrimaryKeysSafe(md, catalog, schema, t));
                                    List<Map<String, Object>> pulled = fetchRowsByInClause(
                                            conn, dialect, fk.parentTable(), pCols, fk.parentColumn(), fkVals, MAX_SUBSET_CHILD_ROWS_PER_TABLE);
                                    int added = appendDedupRows(fk.parentTable(), pulled,
                                            tablePrimaryKeys.get(fk.parentTable()), tableRows, tableRowDedupKeys);
                                    if (added > 0 && !exploredMeta.contains(fk.parentTable().toLowerCase(Locale.ROOT))) {
                                        frontier.add(fk.parentTable());
                                    }
                                }
                            }
                        }
                    }

                    // 2b. 下游子表（getExportedKeys）
                    if (includeChildren && firstVisit) {
                        for (FkEdge fk : discoverExportedFks(md, catalog, schema, currentTbl)) {
                            if (fkDedup.add(fkKey(fk))) discoveredFks.add(fk);
                            List<Object> pkVals = collectDistinctColumnValues(currRows, fk.parentColumn(), 500);
                            if (!pkVals.isEmpty()) {
                                List<String> cCols = tableColumns.computeIfAbsent(fk.childTable(),
                                        t -> loadColumnsSafe(md, catalog, schema, t));
                                if (!cCols.isEmpty()) {
                                    tablePrimaryKeys.computeIfAbsent(fk.childTable(),
                                            t -> loadPrimaryKeysSafe(md, catalog, schema, t));
                                    List<Map<String, Object>> pulled = fetchRowsByInClause(
                                            conn, dialect, fk.childTable(), cCols, fk.childColumn(), pkVals, MAX_SUBSET_CHILD_ROWS_PER_TABLE);
                                    int added = appendDedupRows(fk.childTable(), pulled,
                                            tablePrimaryKeys.get(fk.childTable()), tableRows, tableRowDedupKeys);
                                    if (added > 0 && !exploredMeta.contains(fk.childTable().toLowerCase(Locale.ROOT))) {
                                        frontier.add(fk.childTable());
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3. 尽量获取每张涉及表的 CREATE TABLE DDL
            for (String tbl : tableRows.keySet()) {
                tableCreateDdls.put(tbl, fetchOrSynthesizeCreateDdl(conn, dialect, dbName, tbl,
                        tableColumns.getOrDefault(tbl, Collections.emptyList()),
                        tablePrimaryKeys.getOrDefault(tbl, Collections.emptyList())));
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "外键闭包脱敏子集导出失败：" + SqlQueryService.sanitizeDbError(ex));
        }

        // 4. 构建 FK 列等价类（Union-Find），确保外键两端敏感列使用完全一致的 HMAC 规则与域标签
        Map<String, String> fkEquivalenceDomain = buildFkColumnEquivalenceDomains(discoveredFks);
        Map<String, String> effectiveMaskRuleByTableCol = resolveSubsetMaskRules(
                dbName, tableColumns, activeRules, fkEquivalenceDomain);

        // 对所有行应用确定性 HMAC 一致脱敏
        Map<String, String> maskedColumnsReport = new LinkedHashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : tableRows.entrySet()) {
            String tbl = entry.getKey();
            for (Map<String, Object> row : entry.getValue()) {
                for (String col : new ArrayList<>(row.keySet())) {
                    String tcKey = (tbl + "." + col).toLowerCase(Locale.ROOT);
                    String maskRule = effectiveMaskRuleByTableCol.get(tcKey);
                    if (maskRule != null) {
                        Object rawVal = row.get(col);
                        String domain = fkEquivalenceDomain.getOrDefault(tcKey, tcKey);
                        String effectiveType = (rawVal instanceof Number && fkEquivalenceDomain.containsKey(tcKey))
                                ? "NUMERIC_FK" : maskRule;
                        row.put(col, deterministicHmacMask(rawVal, effectiveType, hmacSecret, domain));
                        maskedColumnsReport.put(tbl + "." + col, "HMAC_" + effectiveType);
                    }
                }
            }
        }

        // 5. Kahn 拓扑排序（父表在子表之前）
        TopologicalSortResult topo = kahnTopologicalSortTables(tableRows.keySet(), discoveredFks);

        // 6. 渲染完整可执行 SQL 脚本（反序 DROP -> 正序 CREATE -> 正序 INSERT）
        StringBuilder script = new StringBuilder(4096);
        script.append("-- ============================================================================\n")
                .append("-- 稳骥 Pacer 外键闭包参照完整脱敏子集脚本\n")
                .append("-- 来源实例: ").append(inst.getName()).append(" (").append(dbName).append(")\n")
                .append("-- 根表: ").append(rootTable)
                .append(" | 拓扑表数: ").append(topo.order().size())
                .append(" | 一致脱敏列: ").append(maskedColumnsReport.size()).append("\n")
                .append("-- ============================================================================\n\n");

        if (includeDropTable) {
            List<String> reverseOrder = new ArrayList<>(topo.order());
            Collections.reverse(reverseOrder);
            script.append("-- 1. 反拓扑序清理目标测试表（子表先于父表）\n");
            for (String tbl : reverseOrder) {
                script.append("DROP TABLE IF EXISTS ").append(dialect.quoteIdentifier(tbl)).append(";\n");
            }
            script.append("\n");
        }

        script.append("-- 2. 拓扑序重建表结构（父表先于子表）\n");
        for (String tbl : topo.order()) {
            String ddl = tableCreateDdls.get(tbl);
            if (ddl != null && !ddl.isBlank()) {
                script.append(ddl.trim().endsWith(";") ? ddl.trim() : (ddl.trim() + ";")).append("\n\n");
            }
        }

        script.append("-- 3. 拓扑序写入确定性 HMAC 一致脱敏数据\n");
        Map<String, Integer> tableRowCounts = new LinkedHashMap<>();
        int totalRowsExported = 0;
        for (String tbl : topo.order()) {
            List<Map<String, Object>> rows = tableRows.getOrDefault(tbl, Collections.emptyList());
            List<String> cols = tableColumns.getOrDefault(tbl, Collections.emptyList());
            tableRowCounts.put(tbl, rows.size());
            totalRowsExported += rows.size();
            if (rows.isEmpty() || cols.isEmpty()) continue;

            script.append("-- 表 ").append(tbl).append(" (").append(rows.size()).append(" 行)\n");
            String colList = joinQuoted(dialect, cols);
            for (Map<String, Object> row : rows) {
                StringBuilder vals = new StringBuilder();
                for (int i = 0; i < cols.size(); i++) {
                    if (i > 0) vals.append(", ");
                    vals.append(SqlLiteral.of(row.get(cols.get(i)), dialect));
                }
                script.append("INSERT INTO ").append(dialect.quoteIdentifier(tbl))
                        .append(" (").append(colList).append(") VALUES (").append(vals).append(");\n");
            }
            script.append("\n");
        }

        if (!topo.deferredCyclicFks().isEmpty()) {
            script.append("-- 4. 检测到循环外键，建议所有数据导入后再启用以下外键约束\n");
            for (FkEdge fk : topo.deferredCyclicFks()) {
                script.append("-- ALTER TABLE ").append(dialect.quoteIdentifier(fk.childTable()))
                        .append(" ADD CONSTRAINT ").append(dialect.quoteIdentifier(fk.fkName()))
                        .append(" FOREIGN KEY (").append(dialect.quoteIdentifier(fk.childColumn()))
                        .append(") REFERENCES ").append(dialect.quoteIdentifier(fk.parentTable()))
                        .append(" (").append(dialect.quoteIdentifier(fk.parentColumn())).append(");\n");
            }
        }

        List<Map<String, Object>> fkViews = new ArrayList<>();
        for (FkEdge fk : discoveredFks) {
            fkViews.add(Map.of(
                    "parentTable", fk.parentTable(),
                    "parentColumn", fk.parentColumn(),
                    "childTable", fk.childTable(),
                    "childColumn", fk.childColumn(),
                    "fkName", fk.fkName()
            ));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", instanceId);
        out.put("dbName", dbName);
        out.put("rootTable", rootTable);
        out.put("topologicalOrder", topo.order());
        out.put("deferredCyclicFks", topo.deferredCyclicFks().size());
        out.put("tableRowCounts", tableRowCounts);
        out.put("totalTablesExported", topo.order().size());
        out.put("totalRowsExported", totalRowsExported);
        out.put("maskedColumns", maskedColumnsReport);
        out.put("fkEdgesDiscovered", fkViews);
        out.put("sqlScript", script.toString());
        out.put("summary", "外键闭包脱敏子集生成完成：拓扑导出 " + topo.order().size() + " 张表、共 "
                + totalRowsExported + " 行（一致 HMAC 脱敏 " + maskedColumnsReport.size() + " 个字段）");
        return out;
    }

    private static Map<String, String> buildFkColumnEquivalenceDomains(List<FkEdge> fks) {
        Map<String, String> parent = new HashMap<>();
        for (FkEdge fk : fks) {
            String a = (fk.parentTable() + "." + fk.parentColumn()).toLowerCase(Locale.ROOT);
            String b = (fk.childTable() + "." + fk.childColumn()).toLowerCase(Locale.ROOT);
            parent.putIfAbsent(a, a);
            parent.putIfAbsent(b, b);
            String ra = ufFind(parent, a);
            String rb = ufFind(parent, b);
            if (!ra.equals(rb)) {
                String root = ra.compareTo(rb) <= 0 ? ra : rb;
                parent.put(ra, root);
                parent.put(rb, root);
            }
        }
        Map<String, String> domains = new HashMap<>();
        for (String key : parent.keySet()) {
            domains.put(key, "fk_group:" + ufFind(parent, key));
        }
        return domains;
    }

    private static String ufFind(Map<String, String> parent, String x) {
        String r = x;
        while (!r.equals(parent.get(r))) {
            r = parent.get(r);
        }
        String cur = x;
        while (!cur.equals(r)) {
            String next = parent.get(cur);
            parent.put(cur, r);
            cur = next;
        }
        return r;
    }

    private static Map<String, String> resolveSubsetMaskRules(
            String dbName,
            Map<String, List<String>> tableColumns,
            List<DataMaskingRule> activeRules,
            Map<String, String> fkEquivalenceDomain) {
        Map<String, String> ruleByTableCol = new HashMap<>();
        for (Map.Entry<String, List<String>> e : tableColumns.entrySet()) {
            String tbl = e.getKey();
            for (String col : e.getValue()) {
                String key = (tbl + "." + col).toLowerCase(Locale.ROOT);
                String rule = findExplicitMaskRuleType(dbName, tbl, col, activeRules);
                if (rule == null) {
                    rule = inferHeuristicSensitiveType(col);
                }
                if (rule != null) {
                    ruleByTableCol.put(key, rule);
                }
            }
        }
        // 若外键等价类中任一端命中脱敏规则，则同步传播至该外键等价类的全部关联列，保证 JOIN 参照完整性
        Map<String, String> domainRule = new HashMap<>();
        for (Map.Entry<String, String> e : fkEquivalenceDomain.entrySet()) {
            String r = ruleByTableCol.get(e.getKey());
            if (r != null) {
                domainRule.putIfAbsent(e.getValue(), r);
            }
        }
        for (Map.Entry<String, String> e : fkEquivalenceDomain.entrySet()) {
            String r = domainRule.get(e.getValue());
            if (r != null) {
                ruleByTableCol.put(e.getKey(), r);
            }
        }
        return ruleByTableCol;
    }

    // =========================================================================
    // 6A. 多人实时协作排障查询房间
    // =========================================================================

    public List<Map<String, Object>> listCollabRooms(SysUser user, Long instanceId, String status) {
        requireUser(user);
        QueryWrapper<LiveCollabQueryRoom> qw = new QueryWrapper<LiveCollabQueryRoom>()
                .eq("tenant_id", currentTenant(user))
                .orderByDesc("updated_at")
                .orderByDesc("id")
                .last("LIMIT 100");
        if (instanceId != null) qw.eq("instance_id", instanceId);
        if (status != null && !status.isBlank()) qw.eq("status", status.trim().toUpperCase(Locale.ROOT));

        List<LiveCollabQueryRoom> rows = collabRoomMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (LiveCollabQueryRoom r : rows) {
                out.add(toCollabRoomView(r));
            }
        }
        return out;
    }

    public Map<String, Object> createCollabRoom(SysUser user, Map<String, Object> req) {
        requireUser(user);
        String title = str(req.get("title"));
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        if (title.isEmpty()) throw new BusinessException("A0400", "协作排障房间标题不能为空");
        if (instanceId == null) throw new BusinessException("A0400", "必须指定协作房间绑定的数据库实例");
        dbInstanceService.requireInstanceAccess(instanceId, user);

        String roomCode = str(req.get("roomCode"));
        if (roomCode.isEmpty()) {
            roomCode = "ROOM-" + generateRandomHex(6).toUpperCase(Locale.ROOT);
        }
        if (!SAFE_ROOM_CODE.matcher(roomCode).matches()) {
            throw new BusinessException("A0400", "房间码仅允许字母、数字、下划线与连字符（4~64位）");
        }
        int ttlHours = parseInt(req.get("ttlHours")) != null ? Math.max(1, Math.min(parseInt(req.get("ttlHours")), 168)) : 24;
        String initialSql = req.get("sharedSql") != null ? String.valueOf(req.get("sharedSql")) : "";

        Date now = nowDate();
        Map<String, Object> initCursors = new LinkedHashMap<>();
        initCursors.put(user.getUsername(), Map.of(
                "username", user.getUsername(),
                "realName", nz(user.getRealName()).isEmpty() ? user.getUsername() : user.getRealName(),
                "line", 1,
                "column", 1,
                "updatedAt", now.getTime()
        ));

        LiveCollabQueryRoom room = LiveCollabQueryRoom.builder()
                .tenantId(currentTenant(user))
                .roomCode(roomCode)
                .title(truncate(title, 160))
                .hostUsername(user.getUsername())
                .instanceId(instanceId)
                .dbName(dbName)
                .sharedSql(initialSql)
                .cursorMapJson(toJson(initCursors))
                .annotationsJson("[]")
                .status("ACTIVE")
                .expiresAt(new Date(now.getTime() + ttlHours * 3600_000L))
                .createdAt(now)
                .updatedAt(now)
                .build();
        collabRoomMapper.insert(room);
        return toCollabRoomView(room);
    }

    public Map<String, Object> getCollabRoom(SysUser user, String roomCode) {
        requireUser(user);
        LiveCollabQueryRoom room = requireCollabRoom(user, roomCode);
        dbInstanceService.requireInstanceAccess(room.getInstanceId(), user);
        return toCollabRoomView(room);
    }

    public SseEmitter subscribeCollabRoomStream(SysUser user, String roomCode) {
        requireUser(user);
        LiveCollabQueryRoom room = requireCollabRoom(user, roomCode);
        dbInstanceService.requireInstanceAccess(room.getInstanceId(), user);
        String key = currentTenant(user) + ":" + room.getRoomCode();
        SseEmitter emitter = new SseEmitter(30L * 60L * 1000L);
        CopyOnWriteArrayList<SseEmitter> list = collabRoomEmitters.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        while (list.size() >= 32) {
            SseEmitter old = list.remove(0);
            try { old.complete(); } catch (Exception ignored) {}
        }
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> { list.remove(emitter); try { emitter.complete(); } catch (Exception ignored) {} });
        emitter.onError(e -> { list.remove(emitter); try { emitter.complete(); } catch (Exception ignored) {} });
        try {
            emitter.send(SseEmitter.event().name("collab_room_connected").data(toCollabRoomView(room)));
        } catch (Exception ignored) {
        }
        return emitter;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> syncCollabRoomState(SysUser user, String roomCode, Map<String, Object> req) {
        requireUser(user);
        LiveCollabQueryRoom room = requireCollabRoom(user, roomCode);
        dbInstanceService.requireInstanceAccess(room.getInstanceId(), user);

        if ("CLOSED".equalsIgnoreCase(room.getStatus())) {
            throw new BusinessException("A0400", "该协作排障房间已关闭，无法继续同步编辑状态");
        }

        Date now = nowDate();
        if (req.containsKey("sharedSql") && req.get("sharedSql") != null) {
            room.setSharedSql(String.valueOf(req.get("sharedSql")));
        }

        // 合并当前用户光标与在线成员列表
        Map<String, Object> cursorMap = new LinkedHashMap<>(parseMap(room.getCursorMapJson()));
        Map<String, Object> myCursor = new LinkedHashMap<>();
        myCursor.put("username", user.getUsername());
        myCursor.put("realName", nz(user.getRealName()).isEmpty() ? user.getUsername() : user.getRealName());
        if (req.get("cursor") instanceof Map<?, ?> cm) {
            myCursor.put("line", parseInt(cm.get("line")) != null ? parseInt(cm.get("line")) : 1);
            myCursor.put("column", parseInt(cm.get("column")) != null ? parseInt(cm.get("column")) : 1);
            if (cm.get("selection") != null) myCursor.put("selection", cm.get("selection"));
        } else {
            myCursor.put("line", parseInt(req.get("line")) != null ? parseInt(req.get("line")) : 1);
            myCursor.put("column", parseInt(req.get("column")) != null ? parseInt(req.get("column")) : 1);
        }
        myCursor.put("updatedAt", now.getTime());
        cursorMap.put(user.getUsername(), myCursor);
        room.setCursorMapJson(toJson(cursorMap));

        // 合并行内批注（支持全量替换 annotations 或追加单条 annotation）
        if (req.get("annotations") instanceof List<?> annList) {
            room.setAnnotationsJson(toJson(annList));
        } else if (req.get("annotation") instanceof Map<?, ?> newAnn) {
            List<Map<String, Object>> anns = parseListOfMaps(room.getAnnotationsJson());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", "ann_" + clock.millis());
            item.put("author", user.getUsername());
            item.put("authorName", nz(user.getRealName()).isEmpty() ? user.getUsername() : user.getRealName());
            item.put("line", parseInt(newAnn.get("line")) != null ? parseInt(newAnn.get("line")) : 1);
            item.put("content", truncate(str(newAnn.get("content")), 500));
            item.put("createdAt", now.getTime());
            anns.add(item);
            if (anns.size() > 100) anns = anns.subList(anns.size() - 100, anns.size());
            room.setAnnotationsJson(toJson(anns));
        }

        if (req.get("status") != null) {
            String nextStatus = str(req.get("status")).toUpperCase(Locale.ROOT);
            if ("ACTIVE".equals(nextStatus) || "CLOSED".equals(nextStatus)) {
                room.setStatus(nextStatus);
            }
        }
        room.setUpdatedAt(now);
        collabRoomMapper.updateById(room);

        Map<String, Object> view = toCollabRoomView(room);
        broadcastCollabRoomUpdate(room, cursorMap.keySet(), "collab_room_sync", view);
        return view;
    }

    public Map<String, Object> executeCollabRoomSharedSql(SysUser user, String roomCode, Map<String, Object> req) {
        requireUser(user);
        LiveCollabQueryRoom room = requireCollabRoom(user, roomCode);
        DbInstance inst = dbInstanceService.requireInstanceAccess(room.getInstanceId(), user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        String dbName = requireSafeDbName(room.getDbName(), "目标数据库");

        String sql = (req != null && req.get("sql") != null && !str(req.get("sql")).isEmpty())
                ? String.valueOf(req.get("sql")).trim()
                : nz(room.getSharedSql()).trim();
        if (sql.isEmpty()) {
            throw new BusinessException("A0400", "协作房间共享 SQL 不能为空");
        }
        SqlQueryService.validateReadOnlySql(sql, false, dbType);

        List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                ? dataMaskingRuleService.listActiveRulesForInstance(inst.getId()) : Collections.emptyList();
        if (!activeRules.isEmpty()) {
            List<SqlMaskingResolver.SideChannelViolation> violations =
                    SqlMaskingResolver.detectSensitiveSideChannelViolations(sql, dbType, dbName, activeRules);
            if (!violations.isEmpty()) {
                throw new BusinessException("A0403", "安全拦截：共享查询涉及敏感列侧信道风险");
            }
        }

        int limit = (req != null && parseInt(req.get("limit")) != null)
                ? Math.max(1, Math.min(parseInt(req.get("limit")), MAX_COLLAB_ROWS)) : 200;

        long startMs = clock.millis();
        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> maskedColumns = new LinkedHashMap<>();
        List<SqlMaskingResolver.ResolvedMask> appliedMasks = new ArrayList<>();

        try (Connection conn = openReadPreferredConnection(inst, dbType, dbName, DEFAULT_TIMEOUT_SEC)) {
            try { conn.setReadOnly(true); } catch (Exception ignored) {}
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                st.setMaxRows(limit);
                try (ResultSet rs = st.executeQuery(sql)) {
                    extractAndMaskResultSet(rs, sql, dbType, dbName, activeRules,
                            columns, rows, maskedColumns, appliedMasks);
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "协作房间执行共享 SQL 失败：" + SqlQueryService.sanitizeDbError(ex));
        }

        if (sensitiveRowBudgetService != null && !rows.isEmpty()) {
            String level = SensitiveRowBudgetService.classifyFromResolvedMasks(appliedMasks);
            sensitiveRowBudgetService.checkAndConsume(user, level, rows.size(), inst.getId(), dbName);
        }

        long durationMs = Math.max(1L, clock.millis() - startMs);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("executedBy", user.getUsername());
        snapshot.put("executedAt", clock.millis());
        snapshot.put("sql", sql);
        snapshot.put("columns", columns);
        snapshot.put("rows", rows.size() > 100 ? rows.subList(0, 100) : rows);
        snapshot.put("maskedColumns", maskedColumns);
        snapshot.put("totalRows", rows.size());
        snapshot.put("durationMs", durationMs);

        room.setSharedSql(sql);
        room.setLastResultSnapshotJson(toJson(snapshot));
        room.setUpdatedAt(nowDate());
        collabRoomMapper.updateById(room);

        Map<String, Object> cursorMap = parseMap(room.getCursorMapJson());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("room", toCollabRoomView(room));
        out.put("columns", columns);
        out.put("rows", rows);
        out.put("maskedColumns", maskedColumns);
        out.put("totalRows", rows.size());
        out.put("durationMs", durationMs);

        broadcastCollabRoomUpdate(room, cursorMap.keySet(), "collab_room_result", out);
        return out;
    }

    private void broadcastCollabRoomUpdate(LiveCollabQueryRoom room, Set<String> participants,
                                           String eventName, Map<String, Object> payload) {
        String key = normTenant(room.getTenantId()) + ":" + room.getRoomCode();
        CopyOnWriteArrayList<SseEmitter> emitters = collabRoomEmitters.get(key);
        if (emitters != null && !emitters.isEmpty()) {
            for (SseEmitter em : emitters) {
                try {
                    em.send(SseEmitter.event().name(eventName).data(payload));
                } catch (Exception ex) {
                    emitters.remove(em);
                    try { em.complete(); } catch (Exception ignored) {}
                }
            }
        }
        if (realtimeEventBus != null) {
            try {
                Set<String> targets = new LinkedHashSet<>(participants);
                if (room.getHostUsername() != null && !room.getHostUsername().isBlank()) {
                    targets.add(room.getHostUsername());
                }
                realtimeEventBus.publishPendingApprovalsChanged(targets.isEmpty() ? null : targets);
            } catch (Exception ex) {
                log.debug("[CollabRoom] 实时总线通知跳过 room={}: {}", room.getRoomCode(), ex.getMessage());
            }
        }
    }

    // =========================================================================
    // 6B. 移动端锁屏离线推送网关
    // =========================================================================

    public Map<String, Object> registerMobilePushSubscription(SysUser user, Map<String, Object> req) {
        requireUser(user);
        String deviceId = str(req.get("deviceId"));
        String platform = normalizeMobilePlatform(str(req.get("platform")));
        String pushChannel = normalizePushChannel(str(req.get("pushChannel")));
        String endpointUrl = str(req.get("endpointUrl"));
        String authSecret = req.get("authSecret") != null ? String.valueOf(req.get("authSecret")).trim() : "";
        String eventTypes = str(req.get("eventTypes"));
        if (eventTypes.isEmpty()) {
            eventTypes = "ticket.approval,breakglass.activated,cdc.alert,schema.drift";
        }
        int enabled = req.get("enabled") == null || Boolean.TRUE.equals(parseBool(req.get("enabled"))) ? 1 : 0;

        if (deviceId.isEmpty() || deviceId.length() > 128) {
            throw new BusinessException("A0400", "设备标识 deviceId 不能为空且长度不得超过 128");
        }
        if (endpointUrl.isEmpty() || endpointUrl.length() > 512) {
            throw new BusinessException("A0400", "推送网关地址 endpointUrl 不能为空且长度不得超过 512");
        }

        // 严格 SSRF 校验（拦截内网、回环、云元数据与非 HTTPS 出口）
        outboundUrlValidator.validateOrThrow(endpointUrl);

        String tenantId = currentTenant(user);
        MobilePushSubscription existing = mobilePushMapper.selectOne(new QueryWrapper<MobilePushSubscription>()
                .eq("tenant_id", tenantId)
                .eq("username", user.getUsername())
                .eq("device_id", deviceId)
                .last("LIMIT 1"));

        Date now = nowDate();
        MobilePushSubscription entity = existing != null ? existing : new MobilePushSubscription();
        if (existing == null) {
            entity.setTenantId(tenantId);
            entity.setUsername(user.getUsername());
            entity.setDeviceId(deviceId);
            entity.setCreatedAt(now);
        }

        entity.setPlatform(platform);
        entity.setPushChannel(pushChannel);
        entity.setEndpointUrl(endpointUrl);
        if (!authSecret.isEmpty()) {
            if (dbCredentialCrypto == null) {
                throw new BusinessException("B0500", "凭据加密组件未就绪，拒绝明文落库推送鉴权密钥");
            }
            entity.setAuthSecretEnc(dbCredentialCrypto.encrypt(authSecret));
        }
        entity.setEventTypes(truncate(eventTypes, 255));
        entity.setEnabled(enabled);
        entity.setUpdatedAt(now);

        if (existing == null) {
            mobilePushMapper.insert(entity);
        } else {
            mobilePushMapper.updateById(entity);
        }
        return toMobilePushView(entity);
    }

    public List<Map<String, Object>> listMobilePushSubscriptions(SysUser user, boolean allUsers) {
        requireUser(user);
        QueryWrapper<MobilePushSubscription> qw = new QueryWrapper<MobilePushSubscription>()
                .eq("tenant_id", currentTenant(user))
                .orderByDesc("updated_at")
                .orderByDesc("id")
                .last("LIMIT 200");
        if (!allUsers) {
            qw.eq("username", user.getUsername());
        }
        List<MobilePushSubscription> rows = mobilePushMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (MobilePushSubscription sub : rows) {
                out.add(toMobilePushView(sub));
            }
        }
        return out;
    }

    public Map<String, Object> sendTestMobilePush(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long subscriptionId = parseLong(req.get("subscriptionId"));
        String deviceId = str(req.get("deviceId"));
        String eventType = str(req.get("eventType")).isEmpty() ? "ticket.approval" : str(req.get("eventType"));
        String title = str(req.get("title")).isEmpty() ? "稳骥 Pacer 移动端离线唤醒测试" : str(req.get("title"));
        String body = str(req.get("body")).isEmpty() ? "您的审批待办与安全告警离线推送通道已连接成功" : str(req.get("body"));

        MobilePushSubscription sub = null;
        if (subscriptionId != null) {
            sub = mobilePushMapper.selectById(subscriptionId);
            if (sub == null || !currentTenant(user).equals(normTenant(sub.getTenantId()))
                    || !user.getUsername().equalsIgnoreCase(sub.getUsername())) {
                throw new BusinessException("A0404", "推送订阅记录不存在或无权操作");
            }
        } else if (!deviceId.isEmpty()) {
            sub = mobilePushMapper.selectOne(new QueryWrapper<MobilePushSubscription>()
                    .eq("tenant_id", currentTenant(user))
                    .eq("username", user.getUsername())
                    .eq("device_id", deviceId)
                    .last("LIMIT 1"));
        } else {
            sub = mobilePushMapper.selectOne(new QueryWrapper<MobilePushSubscription>()
                    .eq("tenant_id", currentTenant(user))
                    .eq("username", user.getUsername())
                    .eq("enabled", 1)
                    .orderByDesc("updated_at")
                    .last("LIMIT 1"));
        }
        if (sub == null) {
            throw new BusinessException("A0404", "尚未注册可用的移动端离线推送订阅");
        }

        return deliverSingleMobilePush(sub, eventType, title, body, Map.of("testPing", true));
    }

    public Map<String, Object> deliverSingleMobilePush(MobilePushSubscription sub, String eventType,
                                                       String title, String body, Map<String, Object> extra) {
        outboundUrlValidator.validateOrThrow(sub.getEndpointUrl());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", eventType);
        payload.put("deviceId", sub.getDeviceId());
        payload.put("platform", sub.getPlatform());
        payload.put("pushChannel", sub.getPushChannel());
        payload.put("username", sub.getUsername());
        payload.put("title", title);
        payload.put("body", body);
        payload.put("timestamp", clock.millis());
        if (extra != null && !extra.isEmpty()) {
            payload.put("extra", extra);
        }
        String jsonBody = toJson(payload);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=UTF-8");
        headers.put("X-Pacer-Event", eventType);
        if (sub.getAuthSecretEnc() != null && !sub.getAuthSecretEnc().isBlank() && dbCredentialCrypto != null) {
            String plainSecret = dbCredentialCrypto.decrypt(sub.getAuthSecretEnc());
            String sig = toHex(computeHmacSha256(plainSecret, jsonBody));
            headers.put("X-Pacer-Push-Signature", "sha256=" + sig);
            headers.put("Authorization", "Bearer " + plainSecret);
        }

        int httpCode;
        boolean delivered;
        String message;
        try {
            httpCode = pushPoster.post(sub.getEndpointUrl(), jsonBody, headers);
            delivered = httpCode >= 200 && httpCode < 300;
            message = delivered ? "推送网关已接收离线唤醒消息（HTTP " + httpCode + "）"
                    : "推送网关返回非成功状态码 HTTP " + httpCode;
        } catch (Exception ex) {
            httpCode = 0;
            delivered = false;
            message = "推送投递失败：" + safeShortMsg(ex);
        }

        if (delivered) {
            sub.setLastPushedAt(nowDate());
            sub.setUpdatedAt(nowDate());
            mobilePushMapper.updateById(sub);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subscriptionId", sub.getId());
        out.put("deviceId", sub.getDeviceId());
        out.put("platform", sub.getPlatform());
        out.put("eventType", eventType);
        out.put("delivered", delivered);
        out.put("httpStatus", httpCode);
        out.put("pushedAt", sub.getLastPushedAt());
        out.put("message", message);
        return out;
    }

    // =========================================================================
    // 共享底层辅助方法
    // =========================================================================

    private List<String> loadColumnsSafe(DatabaseMetaData md, String catalog, String schema, String table) {
        List<String> cols = new ArrayList<>();
        try (ResultSet rs = md.getColumns(catalog, schema, table, "%")) {
            while (rs != null && rs.next()) {
                String c = rs.getString("COLUMN_NAME");
                if (isValidIdentifier(c)) cols.add(c);
            }
        } catch (Exception ignored) {
        }
        if (cols.isEmpty() && schema == null && catalog != null) {
            try (ResultSet rs = md.getColumns(null, catalog, table, "%")) {
                while (rs != null && rs.next()) {
                    String c = rs.getString("COLUMN_NAME");
                    if (isValidIdentifier(c)) cols.add(c);
                }
            } catch (Exception ignored) {
            }
        }
        return cols;
    }

    private List<String> loadPrimaryKeysSafe(DatabaseMetaData md, String catalog, String schema, String table) {
        List<String> pks = new ArrayList<>();
        try (ResultSet rs = md.getPrimaryKeys(catalog, schema, table)) {
            while (rs != null && rs.next()) {
                String c = rs.getString("COLUMN_NAME");
                if (isValidIdentifier(c)) pks.add(c);
            }
        } catch (Exception ignored) {
        }
        return pks;
    }

    private List<FkEdge> discoverImportedFks(DatabaseMetaData md, String catalog, String schema, String childTable) {
        List<FkEdge> list = new ArrayList<>();
        try (ResultSet rs = md.getImportedKeys(catalog, schema, childTable)) {
            while (rs != null && rs.next()) {
                String pkTbl = rs.getString("PKTABLE_NAME");
                String pkCol = rs.getString("PKCOLUMN_NAME");
                String fkCol = rs.getString("FKCOLUMN_NAME");
                String fkName = nz(rs.getString("FK_NAME"));
                if (isValidIdentifier(pkTbl) && isValidIdentifier(pkCol) && isValidIdentifier(fkCol)) {
                    list.add(new FkEdge(pkTbl, pkCol, childTable, fkCol, fkName.isEmpty() ? ("fk_" + childTable + "_" + fkCol) : fkName));
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private List<FkEdge> discoverExportedFks(DatabaseMetaData md, String catalog, String schema, String parentTable) {
        List<FkEdge> list = new ArrayList<>();
        try (ResultSet rs = md.getExportedKeys(catalog, schema, parentTable)) {
            while (rs != null && rs.next()) {
                String fkTbl = rs.getString("FKTABLE_NAME");
                String fkCol = rs.getString("FKCOLUMN_NAME");
                String pkCol = rs.getString("PKCOLUMN_NAME");
                String fkName = nz(rs.getString("FK_NAME"));
                if (isValidIdentifier(fkTbl) && isValidIdentifier(fkCol) && isValidIdentifier(pkCol)) {
                    list.add(new FkEdge(parentTable, pkCol, fkTbl, fkCol, fkName.isEmpty() ? ("fk_" + fkTbl + "_" + fkCol) : fkName));
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private List<Map<String, Object>> fetchRowsByInClause(
            Connection conn, SqlDialect dialect, String table, List<String> cols,
            String matchCol, List<Object> values, int maxRows) throws SQLException {
        if (values.isEmpty() || cols.isEmpty()) return Collections.emptyList();
        List<Map<String, Object>> collected = new ArrayList<>();
        int chunkSize = 100;
        for (int i = 0; i < values.size() && collected.size() < maxRows; i += chunkSize) {
            List<Object> chunk = values.subList(i, Math.min(values.size(), i + chunkSize));
            String placeholders = String.join(", ", Collections.nCopies(chunk.size(), "?"));
            int remaining = maxRows - collected.size();
            String sql = "SELECT " + joinQuoted(dialect, cols) + " FROM " + dialect.quoteIdentifier(table)
                    + " WHERE " + dialect.quoteIdentifier(matchCol) + " IN (" + placeholders + ")"
                    + (dialect == SqlDialect.ORACLE ? (" FETCH FIRST " + remaining + " ROWS ONLY") : (" LIMIT " + remaining));
            collected.addAll(fetchRawRows(conn, sql, chunk, cols, remaining));
        }
        return collected;
    }

    private List<Map<String, Object>> fetchRawRows(Connection conn, String sql, List<Object> params,
                                                   List<String> cols, int maxRows) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
            ps.setMaxRows(maxRows);
            for (int i = 0; i < params.size(); i++) {
                bindPreparedParam(ps, i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && out.size() < maxRows) {
                    Map<String, Object> row = new LinkedHashMap<>(cols.size() * 2);
                    for (int i = 0; i < cols.size(); i++) {
                        row.put(cols.get(i), rs.getObject(i + 1));
                    }
                    out.add(row);
                }
            }
        }
        return out;
    }

    private static int appendDedupRows(String table, List<Map<String, Object>> rows, List<String> pkCols,
                                       Map<String, List<Map<String, Object>>> tableRows,
                                       Map<String, Set<String>> dedupKeys) {
        List<Map<String, Object>> target = tableRows.computeIfAbsent(table, k -> new ArrayList<>());
        Set<String> seen = dedupKeys.computeIfAbsent(table, k -> new HashSet<>());
        int added = 0;
        for (Map<String, Object> row : rows) {
            StringBuilder key = new StringBuilder();
            List<String> keyCols = (pkCols != null && !pkCols.isEmpty()) ? pkCols : new ArrayList<>(row.keySet());
            for (String kc : keyCols) {
                key.append(getIgnoreCase(row, kc)).append('|');
            }
            if (seen.add(key.toString())) {
                target.add(row);
                added++;
            }
        }
        return added;
    }

    private static List<Object> collectDistinctColumnValues(List<Map<String, Object>> rows, String col, int maxCount) {
        LinkedHashSet<Object> set = new LinkedHashSet<>();
        for (Map<String, Object> r : rows) {
            Object v = getIgnoreCase(r, col);
            if (v != null) {
                set.add(v);
                if (set.size() >= maxCount) break;
            }
        }
        return new ArrayList<>(set);
    }

    private String fetchOrSynthesizeCreateDdl(Connection conn, SqlDialect dialect, String dbName,
                                              String table, List<String> cols, List<String> pks) {
        if (dialect == SqlDialect.MYSQL) {
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(5);
                try (ResultSet rs = st.executeQuery("SHOW CREATE TABLE " + dialect.quoteIdentifier(table))) {
                    if (rs.next()) {
                        String ddl = rs.getString(2);
                        if (ddl != null && !ddl.isBlank()) return ddl;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        StringBuilder sb = new StringBuilder("CREATE TABLE ").append(dialect.quoteIdentifier(table)).append(" (\n");
        for (int i = 0; i < cols.size(); i++) {
            sb.append("  ").append(dialect.quoteIdentifier(cols.get(i))).append(" VARCHAR(255)");
            if (i < cols.size() - 1 || !pks.isEmpty()) sb.append(',');
            sb.append('\n');
        }
        if (!pks.isEmpty()) {
            sb.append("  PRIMARY KEY (").append(joinQuoted(dialect, pks)).append(")\n");
        }
        return sb.append(");").toString();
    }

    private void extractAndMaskResultSet(ResultSet rs, String sqlForAst, String dbType, String dbName,
                                         List<DataMaskingRule> activeRules,
                                         List<String> columns,
                                         List<Map<String, Object>> rows,
                                         Map<String, String> maskedColumns,
                                         List<SqlMaskingResolver.ResolvedMask> appliedMasks) throws SQLException {
        ResultSetMetaData metaData = rs.getMetaData();
        int colCount = metaData.getColumnCount();
        List<SqlMaskingResolver.ResultColumnMeta> colMetas = new ArrayList<>(colCount);

        for (int i = 1; i <= colCount; i++) {
            final int idx = i;
            String label = safeMeta(() -> metaData.getColumnLabel(idx));
            String origCol = safeMeta(() -> metaData.getColumnName(idx));
            String origTable = safeMeta(() -> metaData.getTableName(idx));
            String origSchema = safeMeta(() -> {
                String s = metaData.getSchemaName(idx);
                return (s != null && !s.isEmpty()) ? s : metaData.getCatalogName(idx);
            });
            String display = !label.isEmpty() ? label : (!origCol.isEmpty() ? origCol : ("col_" + i));
            columns.add(display);
            colMetas.add(new SqlMaskingResolver.ResultColumnMeta(display, origCol, origTable, origSchema));
        }

        Map<Integer, SqlMaskingResolver.ResolvedMask> resolvedMasks = activeRules.isEmpty()
                ? Collections.emptyMap()
                : SqlMaskingResolver.resolveColumnMasks(sqlForAst, dbType, dbName, activeRules, colMetas);
        if (!resolvedMasks.isEmpty()) {
            appliedMasks.addAll(resolvedMasks.values());
        }

        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= colCount; i++) {
                String colName = columns.get(i - 1);
                Object val = rs.getObject(i);
                SqlQueryService.FormattedCell cell = SqlQueryService.formatCellValue(val, 4096);
                String rawStr = cell.text();
                SqlMaskingResolver.ResolvedMask mask = resolvedMasks.get(i - 1);
                if (mask != null && !"NULL".equals(rawStr)) {
                    String masked = mask.forceFullMask()
                            ? maskingEngine.mask(rawStr, "FULL", null, null)
                            : maskingEngine.mask(rawStr, mask.rule().getRuleType(),
                            mask.rule().getCustomRegex(), mask.rule().getCustomReplacement());
                    row.put(colName, masked);
                    maskedColumns.put(colName, mask.displayRuleName());
                } else {
                    row.put(colName, rawStr);
                }
            }
            rows.add(row);
        }
    }

    private Connection openReadPreferredConnection(DbInstance inst, String dbType, String dbName, int timeoutSec) throws SQLException {
        String pwd = dbInstanceService.resolvePassword(inst);
        if (inst.getReadOnlyJdbcUrl() != null && !inst.getReadOnlyJdbcUrl().isBlank()) {
            try {
                String roUrl = (dbName != null && !dbName.isBlank())
                        ? JdbcUrlSecurityValidator.withDatabase(dbType, inst.getReadOnlyJdbcUrl().trim(), dbName)
                        : JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, inst.getReadOnlyJdbcUrl().trim());
                return targetDataSourceManager.getConnection(inst, roUrl, inst.getUsername(), pwd, timeoutSec);
            } catch (Exception ignored) {
            }
        }
        String url = (dbName != null && !dbName.isBlank())
                ? JdbcUrlSecurityValidator.withDatabase(dbType, inst.getJdbcUrl(), dbName)
                : JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, inst.getJdbcUrl());
        return targetDataSourceManager.getConnection(inst, url, inst.getUsername(), pwd, timeoutSec);
    }

    private List<Map<String, Object>> normalizeApiParamsSchema(Object rawSchema, List<String> paramNames) {
        Map<String, Map<String, Object>> supplied = new LinkedHashMap<>();
        List<Map<String, Object>> list = Collections.emptyList();
        if (rawSchema instanceof List<?> rawList) {
            List<Map<String, Object>> tmp = new ArrayList<>();
            for (Object o : rawList) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    tmp.add(copy);
                }
            }
            list = tmp;
        } else if (rawSchema instanceof String s && !s.isBlank()) {
            list = parseListOfMaps(s);
        }

        for (Map<String, Object> m : list) {
            String n = str(m.get("name"));
            if (!n.isEmpty()) {
                String t = str(m.get("type")).toLowerCase(Locale.ROOT);
                if (!Set.of("string", "number", "enum", "date", "datetime").contains(t)) t = "string";
                m.put("type", t);
                m.putIfAbsent("label", n);
                m.putIfAbsent("required", true);
                supplied.put(n, m);
            }
        }

        LinkedHashSet<String> allNames = new LinkedHashSet<>(paramNames);
        allNames.addAll(supplied.keySet());
        List<Map<String, Object>> out = new ArrayList<>();
        for (String n : allNames) {
            Map<String, Object> def = supplied.get(n);
            if (def == null) {
                def = new LinkedHashMap<>();
                def.put("name", n);
                def.put("label", n);
                def.put("type", n.toLowerCase(Locale.ROOT).endsWith("_id") ? "number" : "string");
                def.put("required", true);
            }
            out.add(def);
        }
        return out;
    }

    private static String buildSampleSqlForReadOnlyValidation(String namedSql, List<Map<String, Object>> paramDefs, SqlDialect dialect) {
        Map<String, String> typeByName = new HashMap<>();
        for (Map<String, Object> p : paramDefs) {
            typeByName.put(str(p.get("name")), str(p.get("type")).toLowerCase(Locale.ROOT));
        }
        UltimatePlatformService.CompiledPreparedSql compiled = UltimatePlatformService.compileNamedSqlToPrepared(namedSql);
        String jdbcSql = compiled.jdbcSql();
        StringBuilder sb = new StringBuilder(jdbcSql.length() + 32);
        int idx = 0;
        for (int i = 0; i < jdbcSql.length(); i++) {
            char c = jdbcSql.charAt(i);
            if (c == '?' && idx < compiled.paramNames().size()) {
                String pName = compiled.paramNames().get(idx++);
                String t = typeByName.getOrDefault(pName, "string");
                if ("number".equals(t) || "integer".equals(t) || "decimal".equals(t)) {
                    sb.append("1");
                } else if ("date".equals(t)) {
                    sb.append("'2026-01-01'");
                } else {
                    sb.append("'sample'");
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static int defaultPostPushJson(String targetUrl, String jsonPayload, Map<String, String> headers) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(5000);
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                conn.setRequestProperty(h.getKey(), h.getValue());
            }
        }
        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        try (InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream()) {
            if (is != null) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[512];
                int n = is.read(buf);
                if (n > 0) bos.write(buf, 0, n);
            }
        } catch (Exception ignored) {
        } finally {
            conn.disconnect();
        }
        return code;
    }

    // =========================================================================
    // 租户校验与实体视图转换
    // =========================================================================

    private PublishedDataApi requireDataApi(SysUser user, Long id) {
        if (id == null) throw new BusinessException("A0400", "数据服务接口 ID 不能为空");
        PublishedDataApi api = dataApiMapper.selectById(id);
        if (api == null || !currentTenant(user).equals(normTenant(api.getTenantId()))) {
            throw new BusinessException("A0404", "数据服务接口不存在或无权访问");
        }
        return api;
    }

    private DbParamBaselineSnapshot requireParamSnapshot(SysUser user, Long id) {
        if (id == null) throw new BusinessException("A0400", "参数快照 ID 不能为空");
        DbParamBaselineSnapshot s = paramSnapshotMapper.selectById(id);
        if (s == null || !currentTenant(user).equals(normTenant(s.getTenantId()))) {
            throw new BusinessException("A0404", "内核参数快照不存在或无权访问");
        }
        return s;
    }

    private SqlQualityAssertion requireQualityAssertion(SysUser user, Long id) {
        if (id == null) throw new BusinessException("A0400", "质量断言 ID 不能为空");
        SqlQualityAssertion a = qualityAssertionMapper.selectById(id);
        if (a == null || !currentTenant(user).equals(normTenant(a.getTenantId()))) {
            throw new BusinessException("A0404", "SQL 质量断言规则不存在或无权访问");
        }
        return a;
    }

    private LiveCollabQueryRoom requireCollabRoom(SysUser user, String roomCode) {
        if (roomCode == null || !SAFE_ROOM_CODE.matcher(roomCode.trim()).matches()) {
            throw new BusinessException("A0400", "协作房间码格式非法");
        }
        LiveCollabQueryRoom room = collabRoomMapper.selectOne(new QueryWrapper<LiveCollabQueryRoom>()
                .eq("tenant_id", currentTenant(user))
                .eq("room_code", roomCode.trim())
                .last("LIMIT 1"));
        if (room == null) {
            throw new BusinessException("A0404", "协作排障房间 [" + roomCode + "] 不存在或无权访问");
        }
        return room;
    }

    private Map<String, Object> toPublishedDataApiView(PublishedDataApi api) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", api.getId());
        m.put("tenantId", api.getTenantId());
        m.put("apiCode", api.getApiCode());
        m.put("title", api.getTitle());
        m.put("description", api.getDescription());
        m.put("pathSlug", api.getPathSlug());
        m.put("invokePath", "/api/v1/nextgen-gov/data-apis/invoke/" + api.getPathSlug());
        m.put("openApiPath", "/api/v1/nextgen-gov/data-apis/" + api.getId() + "/openapi-spec");
        m.put("instanceId", api.getInstanceId());
        m.put("dbName", api.getDbName());
        m.put("parameterizedSql", api.getParameterizedSql());
        m.put("paramsSchemaJson", api.getParamsSchemaJson());
        m.put("paramsSchema", parseListOfMaps(api.getParamsSchemaJson()));
        m.put("tokenPrefix", api.getTokenPrefix());
        m.put("qpsLimit", api.getQpsLimit());
        m.put("cacheTtlSec", api.getCacheTtlSec());
        m.put("ipAllowlist", api.getIpAllowlist());
        m.put("enabled", api.getEnabled());
        m.put("callCount", api.getCallCount());
        m.put("createdBy", api.getCreatedBy());
        m.put("createdAt", api.getCreatedAt());
        m.put("updatedAt", api.getUpdatedAt());
        return m;
    }

    private Map<String, Object> toParamSnapshotView(DbParamBaselineSnapshot s, boolean includeVariables) {
        List<Map<String, Object>> violations = parseListOfMaps(s.getBaselineViolationsJson());
        Map<String, String> vars = parseStringMap(s.getVariablesJson());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("tenantId", s.getTenantId());
        m.put("instanceId", s.getInstanceId());
        m.put("dbType", s.getDbType());
        m.put("snapshotLabel", s.getSnapshotLabel());
        m.put("variableCount", vars.size());
        if (includeVariables) {
            m.put("variables", vars);
        }
        m.put("violations", violations);
        m.put("violationCount", violations.size());
        m.put("complianceScore", computeBaselineComplianceScore(violations));
        m.put("capturedBy", s.getCapturedBy());
        m.put("createdAt", s.getCreatedAt());
        return m;
    }

    private Map<String, Object> toQualityAssertionView(SqlQualityAssertion a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("tenantId", a.getTenantId());
        m.put("suiteName", a.getSuiteName());
        m.put("instanceId", a.getInstanceId());
        m.put("dbName", a.getDbName());
        m.put("targetTable", a.getTargetTable());
        m.put("assertionType", a.getAssertionType());
        m.put("assertionSql", a.getAssertionSql());
        m.put("expectedValue", a.getExpectedValue());
        m.put("severity", a.getSeverity());
        m.put("bindToTicketExecution", a.getBindToTicketExecution());
        m.put("enabled", a.getEnabled());
        m.put("lastStatus", a.getLastStatus());
        m.put("lastDetail", a.getLastDetail());
        m.put("lastRunAt", a.getLastRunAt());
        m.put("createdBy", a.getCreatedBy());
        m.put("createdAt", a.getCreatedAt());
        return m;
    }

    private Map<String, Object> toCollabRoomView(LiveCollabQueryRoom r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("tenantId", r.getTenantId());
        m.put("roomCode", r.getRoomCode());
        m.put("title", r.getTitle());
        m.put("hostUsername", r.getHostUsername());
        m.put("instanceId", r.getInstanceId());
        m.put("dbName", r.getDbName());
        m.put("sharedSql", r.getSharedSql());
        m.put("cursorMap", parseMap(r.getCursorMapJson()));
        m.put("annotations", parseListOfMaps(r.getAnnotationsJson()));
        m.put("lastResultSnapshot", parseMap(r.getLastResultSnapshotJson()));
        m.put("status", r.getStatus());
        m.put("expiresAt", r.getExpiresAt());
        m.put("createdAt", r.getCreatedAt());
        m.put("updatedAt", r.getUpdatedAt());
        return m;
    }

    private Map<String, Object> toMobilePushView(MobilePushSubscription s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("tenantId", s.getTenantId());
        m.put("username", s.getUsername());
        m.put("deviceId", s.getDeviceId());
        m.put("platform", s.getPlatform());
        m.put("pushChannel", s.getPushChannel());
        m.put("endpointUrl", s.getEndpointUrl());
        m.put("hasAuthSecret", s.getAuthSecretEnc() != null && !s.getAuthSecretEnc().isBlank());
        m.put("eventTypes", s.getEventTypes());
        m.put("enabled", s.getEnabled());
        m.put("lastPushedAt", s.getLastPushedAt());
        m.put("createdAt", s.getCreatedAt());
        m.put("updatedAt", s.getUpdatedAt());
        return m;
    }

    // =========================================================================
    // 静态工具方法
    // =========================================================================

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static byte[] computeHmacSha256(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static String hmacDigits(byte[] mac, int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append((mac[i % mac.length] & 0xFF) % 10);
        }
        return sb.toString();
    }

    private static String generateScopeToken() {
        return "pda_" + generateRandomHex(16);
    }

    private static String generateRandomHex(int numBytes) {
        byte[] b = new byte[numBytes];
        SECURE_RANDOM.nextBytes(b);
        return toHex(b);
    }

    private static String findExplicitMaskRuleType(String dbName, String table, String col, List<DataMaskingRule> rules) {
        if (rules == null) return null;
        for (DataMaskingRule r : rules) {
            if (r == null || r.getColumnName() == null) continue;
            if (r.getStatus() != null && r.getStatus() == 0) continue;
            boolean dbOk = r.getDbName() == null || r.getDbName().isBlank() || r.getDbName().equalsIgnoreCase(dbName);
            boolean tblOk = r.getTableName() == null || r.getTableName().isBlank() || r.getTableName().equalsIgnoreCase(table);
            if (dbOk && tblOk && r.getColumnName().equalsIgnoreCase(col)) {
                return r.getRuleType();
            }
        }
        return null;
    }

    private static String inferHeuristicSensitiveType(String colName) {
        String c = colName.toLowerCase(Locale.ROOT);
        if (c.contains("password") || c.contains("passwd") || c.contains("secret") || c.contains("token")) return "PASSWORD";
        if (c.contains("id_card") || c.contains("idcard") || c.contains("identity")) return "ID_CARD";
        if (c.contains("bank_card") || c.contains("card_no")) return "BANK_CARD";
        if (c.contains("phone") || c.contains("mobile") || c.contains("tel")) return "PHONE";
        if (c.contains("email") || c.contains("mail")) return "EMAIL";
        if (c.contains("address") || c.contains("addr")) return "ADDRESS";
        return null;
    }

    private static String normalizeAssertionType(String raw) {
        String up = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "ZERO_ROWS", "SCALAR_EQUALS", "NON_NEGATIVE", "ROW_COUNT_MATCH" -> up;
            default -> "ZERO_ROWS";
        };
    }

    private static String normalizeAssertionSeverity(String raw) {
        String up = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "BLOCKER", "WARNING", "INFO" -> up;
            default -> "BLOCKER";
        };
    }

    private static String normalizeMobilePlatform(String raw) {
        String up = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "ANDROID", "IOS", "HARMONYOS" -> up;
            default -> "ANDROID";
        };
    }

    private static String normalizePushChannel(String raw) {
        String up = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "WEBHOOK", "APNS", "FCM", "HMS", "PUSH_GATEWAY" -> up;
            default -> "WEBHOOK";
        };
    }

    private static int maskLevelRank(String lvl) {
        if (lvl == null) return 0;
        return switch (lvl.trim().toUpperCase(Locale.ROOT)) {
            case "L4" -> 4;
            case "L3" -> 3;
            case "L2" -> 2;
            case "L1" -> 1;
            default -> 0;
        };
    }

    private static String rankToMaskLevel(int rank) {
        return switch (rank) {
            case 4 -> "L4";
            case 3 -> "L3";
            case 2 -> "L2";
            case 1 -> "L1";
            default -> null;
        };
    }

    private static void bindPreparedParam(PreparedStatement ps, int index, Object value) throws SQLException {
        if (value == null) ps.setObject(index, null);
        else if (value instanceof BigDecimal bd) ps.setBigDecimal(index, bd);
        else if (value instanceof Long l) ps.setLong(index, l);
        else if (value instanceof Integer i) ps.setInt(index, i);
        else ps.setString(index, String.valueOf(value));
    }

    private static String joinQuoted(SqlDialect dialect, List<String> cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(dialect.quoteIdentifier(cols.get(i)));
        }
        return sb.toString();
    }

    private static String fkKey(FkEdge fk) {
        return (fk.parentTable() + "." + fk.parentColumn() + "<-" + fk.childTable() + "." + fk.childColumn()).toLowerCase(Locale.ROOT);
    }

    private static Object getIgnoreCase(Map<String, Object> row, String col) {
        if (row.containsKey(col)) return row.get(col);
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(col)) return e.getValue();
        }
        return null;
    }

    private Date nowDate() {
        return Date.from(clock.instant());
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

    private static String requireSafeDbName(String rawDb, String label) {
        String safe = JdbcUrlSecurityValidator.validateDbName(rawDb);
        if (safe.isEmpty()) throw new BusinessException("A0400", label + "名称不能为空");
        return safe;
    }

    private static void validateSafeIdentifier(String ident, String label) {
        if (!isValidIdentifier(ident)) {
            throw new BusinessException("A0400", label + " [" + ident + "] 不合法：仅允许字母、数字、下划线与 $，长度 1~64");
        }
    }

    private static boolean isValidIdentifier(String ident) {
        return ident != null && SAFE_IDENTIFIER.matcher(ident.trim()).matches();
    }

    private static String stripQuotes(String s) {
        if (s == null) return "";
        return s.trim().replace("`", "").replace("\"", "").replace("[", "").replace("]", "").trim();
    }

    private static String normalizeObjName(String raw) {
        String s = stripQuotes(raw);
        if (s.isEmpty()) return "";
        int dot = s.lastIndexOf('.');
        if (dot >= 0 && dot < s.length() - 1) s = s.substring(dot + 1);
        return s.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isMysqlFamily(String dbType) {
        return "mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType);
    }

    private static boolean isPostgresFamily(String dbType) {
        return "postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType);
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private List<Map<String, Object>> parseListOfMaps(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        try {
            List<Map<String, Object>> list = objectMapper.readValue(json, new TypeReference<>() {});
            return list != null ? list : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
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

    private Map<String, String> parseStringMap(String json) {
        Map<String, String> out = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (json == null || json.isBlank()) return out;
        try {
            Map<String, Object> raw = objectMapper.readValue(json, new TypeReference<>() {});
            if (raw != null) {
                raw.forEach((k, v) -> out.put(k, v != null ? String.valueOf(v) : ""));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static List<Long> parseLongList(Object raw) {
        List<Long> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                Long id = parseLong(o);
                if (id != null) out.add(id);
            }
        }
        return out;
    }

    @FunctionalInterface
    private interface MetaSupplier {
        String get() throws Exception;
    }

    private static String safeMeta(MetaSupplier s) {
        try {
            String v = s.get();
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String safeShortMsg(Exception ex) {
        return ex != null && ex.getMessage() != null ? truncate(ex.getMessage(), 240) : "未知错误";
    }

    private static String nz(String s) {
        return s == null ? "" : s;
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
            throw new BusinessException("A0400", "参数数值格式非法：" + s);
        }
    }

    private static Integer parseInt(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ex) {
            throw new BusinessException("A0400", "参数整数格式非法：" + s);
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
