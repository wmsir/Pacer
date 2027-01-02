package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DataChangeWebhookMapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.PublishedDataApiMapper;
import com.wmdb.mapper.SqlUnitTestCaseMapper;
import com.wmdb.model.DataChangeWebhook;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.DbInstance;
import com.wmdb.model.PublishedDataApi;
import com.wmdb.model.SqlAuditRule;
import com.wmdb.model.SqlUnitTestCase;
import com.wmdb.model.SysUser;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.utils.SqlSplitUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * V17 动态过滤与只读 GraphQL 数据 API、HMAC 签名出站事件 Webhook、事务自动回滚 SQL 单元测试与 CI SARIF/JUnit 服务
 */
@Slf4j
@Service
public class WebhookAndGraphqlApiService {

    public static final String SARIF_210_SCHEMA =
            "https://docs.oasis-open.org/sarif/sarif/v2.1.0/errata01/os/schemas/sarif-schema-2.1.0.json";
    public static final String HEADER_SIGNATURE_256 = "X-Pacer-Signature-256";
    public static final String HEADER_EVENT = "X-Pacer-Event";
    public static final String HEADER_DELIVERY = "X-Pacer-Delivery";
    public static final String HEADER_TIMESTAMP = "X-Pacer-Timestamp";

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");
    private static final Pattern SAFE_SLUG = Pattern.compile("^[a-z0-9][a-z0-9_-]{1,120}$");
    private static final Pattern SAFE_WEBHOOK_CODE = Pattern.compile("^[A-Za-z0-9_-]{2,64}$");
    private static final Pattern SAFE_HEADER_NAME = Pattern.compile("^[A-Za-z0-9-]{2,64}$");
    private static final Pattern FORBIDDEN_TEST_DDL = Pattern.compile(
            "(?i)\\b(?:DROP\\s+DATABASE|DROP\\s+SCHEMA|TRUNCATE\\s+TABLE|GRANT\\b|REVOKE\\b|CREATE\\s+USER|ALTER\\s+USER|DROP\\s+USER|SHUTDOWN\\b|INTO\\s+OUTFILE|INTO\\s+DUMPFILE|LOAD\\s+DATA)\\b");

    private static final Set<String> FORBIDDEN_SQL_KEYWORDS_AS_COL = Set.of(
            "select", "from", "where", "union", "insert", "update", "delete", "drop", "alter",
            "create", "truncate", "exec", "execute", "grant", "revoke", "sleep", "pg_sleep", "benchmark"
    );
    private static final Set<String> PROTECTED_HTTP_HEADERS = Set.of(
            "host", "content-length", "transfer-encoding", "connection",
            "x-pacer-signature-256", "x-pacer-event", "x-pacer-delivery"
    );

    private static final int DEFAULT_API_LIMIT = 100;
    private static final int MAX_API_LIMIT = 500;
    private static final int MAX_IN_ITEMS = 50;
    private static final int QUERY_TIMEOUT_SEC = 15;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final PublishedDataApiMapper dataApiMapper;
    private final DataChangeWebhookMapper webhookMapper;
    private final SqlUnitTestCaseMapper sqlUnitTestMapper;
    private final DbInstanceService dbInstanceService;
    private final DbInstanceMapper dbInstanceMapper;
    private final TargetDataSourceManager targetDataSourceManager;
    private final DataMaskingRuleService dataMaskingRuleService;
    private final MaskingEngine maskingEngine;
    private final SensitiveRowBudgetService sensitiveRowBudgetService;
    private final OutboundUrlValidator outboundUrlValidator;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final SqlAuditRuleEngine sqlAuditRuleEngine;
    private final ObjectMapper objectMapper;

    private Clock clock = Clock.systemDefaultZone();
    private WebhookHttpPoster webhookPoster = WebhookAndGraphqlApiService::defaultPostWebhookHttp;

    /** 动态 API 1 秒滑动窗口限流桶 */
    private final ConcurrentHashMap<Long, ArrayDeque<Long>> dynamicApiRateWindows = new ConcurrentHashMap<>();

    @FunctionalInterface
    public interface WebhookHttpPoster {
        int post(String targetUrl, String jsonBody, Map<String, String> headers) throws IOException;
    }

    @Autowired
    public WebhookAndGraphqlApiService(
            PublishedDataApiMapper dataApiMapper,
            DataChangeWebhookMapper webhookMapper,
            SqlUnitTestCaseMapper sqlUnitTestMapper,
            DbInstanceService dbInstanceService,
            DbInstanceMapper dbInstanceMapper,
            TargetDataSourceManager targetDataSourceManager,
            @Autowired(required = false) DataMaskingRuleService dataMaskingRuleService,
            @Autowired(required = false) MaskingEngine maskingEngine,
            @Autowired(required = false) SensitiveRowBudgetService sensitiveRowBudgetService,
            @Autowired(required = false) OutboundUrlValidator outboundUrlValidator,
            @Autowired(required = false) DbCredentialCrypto dbCredentialCrypto,
            @Autowired(required = false) SqlAuditRuleEngine sqlAuditRuleEngine,
            @Autowired(required = false) ObjectMapper objectMapper) {
        this.dataApiMapper = dataApiMapper;
        this.webhookMapper = webhookMapper;
        this.sqlUnitTestMapper = sqlUnitTestMapper;
        this.dbInstanceService = dbInstanceService;
        this.dbInstanceMapper = dbInstanceMapper;
        this.targetDataSourceManager = targetDataSourceManager;
        this.dataMaskingRuleService = dataMaskingRuleService;
        this.maskingEngine = maskingEngine != null ? maskingEngine : new MaskingEngine();
        this.sensitiveRowBudgetService = sensitiveRowBudgetService;
        this.outboundUrlValidator = outboundUrlValidator != null ? outboundUrlValidator : new OutboundUrlValidator();
        this.dbCredentialCrypto = dbCredentialCrypto;
        this.sqlAuditRuleEngine = sqlAuditRuleEngine;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    public void setWebhookPoster(WebhookHttpPoster webhookPoster) {
        this.webhookPoster = webhookPoster != null ? webhookPoster : WebhookAndGraphqlApiService::defaultPostWebhookHttp;
    }

    // =========================================================================
    // 1. 动态过滤 Data API (PostgREST 风格安全算子) 与只读 GraphQL 查询引擎
    // =========================================================================

    public record FilterPredicate(String field, String operator, Object value) {
    }

    public record OrderClause(String field, boolean descending) {
    }

    public record ParsedGraphqlFieldCall(
            String responseAlias,
            String apiSlug,
            List<String> selectFields,
            Map<String, Object> whereMap,
            Object orderBy,
            Integer limit,
            Integer offset,
            Map<String, Object> params) {
    }

    /**
     * 基于已发布的 {@link PublishedDataApi} 执行白名单字段投影、参数化动态过滤（eq/ne/gt/gte/lt/lte/in/like）、排序分页与动态脱敏。
     */
    public Map<String, Object> queryPublishedDataApiDynamic(String pathSlug,
                                                            String scopeToken,
                                                            String clientIp,
                                                            Map<String, Object> querySpec) {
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

        // 1. 常量时间校验 Scope Token
        if (scopeToken == null || scopeToken.isBlank()) {
            throw new BusinessException("A0220", "缺少数据服务访问凭证（Scope Token）");
        }
        String suppliedHash = NextGenGovernanceService.sha256Hex(scopeToken.trim());
        String expectedHash = api.getScopeTokenHash() != null ? api.getScopeTokenHash() : "";
        if (!MessageDigest.isEqual(
                suppliedHash.getBytes(StandardCharsets.UTF_8),
                expectedHash.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException("A0301", "Scope Token 校验失败，拒绝访问数据服务接口");
        }

        // 2. IP CIDR 白名单校验
        if (api.getIpAllowlist() != null && !api.getIpAllowlist().isBlank()) {
            if (!NextGenGovernanceService.isIpAllowedByCidrList(clientIp, api.getIpAllowlist())) {
                throw new BusinessException("A0403", "来源 IP [" + safeStr(clientIp) + "] 不在该数据服务接口的 CIDR 白名单范围内");
            }
        }

        // 3. 1 秒滑动窗口 QPS 限流校验
        int qpsLimit = api.getQpsLimit() != null && api.getQpsLimit() > 0 ? api.getQpsLimit() : 30;
        enforceQpsWindow(api.getId() != null ? api.getId() : (long) normSlug.hashCode(), qpsLimit);

        // 4. 加载实例与底层只读 SQL
        DbInstance inst = dbInstanceMapper.selectById(api.getInstanceId());
        if (inst == null) {
            throw new BusinessException("A0404", "数据服务接口关联的底层数据库实例不存在");
        }
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        String dbName = JdbcUrlSecurityValidator.validateDbName(api.getDbName());
        if (dbName.isEmpty()) {
            throw new BusinessException("A0400", "数据服务接口未绑定有效数据库名称");
        }
        SqlDialect dialect = SqlDialect.of(dbType);

        Map<String, Object> spec = querySpec != null ? querySpec : Collections.emptyMap();
        String baseParameterizedSql = stripTrailingSemicolons(api.getParameterizedSql());
        UltimatePlatformService.CompiledPreparedSql baseCompiled =
                UltimatePlatformService.compileNamedSqlToPrepared(baseParameterizedSql);

        List<Map<String, Object>> schemaDefs = parseListOfMaps(api.getParamsSchemaJson());
        Map<String, Map<String, Object>> defByName = new LinkedHashMap<>();
        for (Map<String, Object> fd : schemaDefs) {
            String n = safeObjStr(fd.get("name"));
            if (!n.isEmpty()) defByName.put(n, fd);
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> rawNamedParams = (spec.get("params") instanceof Map<?, ?> m)
                ? (Map<String, Object>) m
                : Collections.emptyMap();
        List<Object> allBoundParams = new ArrayList<>();
        String baseSampleSql = baseParameterizedSql;
        for (String pName : baseCompiled.paramNames()) {
            Map<String, Object> fd = defByName.getOrDefault(pName, Map.of("name", pName, "type", "string", "required", true));
            Object rawVal = rawNamedParams.containsKey(pName) ? rawNamedParams.get(pName) : fd.get("defaultValue");
            Object typed = UltimatePlatformService.validateAndConvertCardParam(fd, rawVal);
            allBoundParams.add(typed);
        }
        baseSampleSql = replacePreparedPlaceholdersForAst(baseCompiled.jdbcSql(), allBoundParams);
        SqlQueryService.validateReadOnlySql(baseSampleSql, false, dbType);

        // 5. 提取基础 SQL 允许暴露的列白名单（若基础 SQL 非 SELECT * 则强制白名单命中）
        Set<String> explicitAllowedColsLower = extractAllowedColumnsFromBaseSql(baseSampleSql, dbType, dbName);
        List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                ? dataMaskingRuleService.listActiveRulesForInstance(inst.getId())
                : Collections.emptyList();

        // 6. 解析并严格白名单校验 selectFields / filters / orderBy / limit / offset
        List<String> selectFields = parseSelectFields(spec.get("selectFields") != null ? spec.get("selectFields") : spec.get("select"),
                explicitAllowedColsLower);
        Object rawFilters = spec.get("filters") != null ? spec.get("filters") : spec.get("where");
        List<FilterPredicate> filters = parseFilterPredicates(rawFilters, explicitAllowedColsLower);
        List<OrderClause> orderClauses = parseOrderByClauses(spec.get("orderBy"), explicitAllowedColsLower);

        int limit = parseIntOrDefault(spec.get("limit"), DEFAULT_API_LIMIT);
        limit = Math.max(1, Math.min(limit, MAX_API_LIMIT));
        int offset = parseIntOrDefault(spec.get("offset"), 0);
        offset = Math.max(0, Math.min(offset, 100_000));

        // 7. 构造外层包装参数化 SQL 与对应 AST 样本 SQL（用于侧信道检测与脱敏血缘解析）
        String selectProjSql;
        if (selectFields.isEmpty()) {
            selectProjSql = "*";
        } else {
            StringBuilder pj = new StringBuilder();
            for (int i = 0; i < selectFields.size(); i++) {
                if (i > 0) pj.append(", ");
                pj.append(dialect.quoteIdentifier(selectFields.get(i)));
            }
            selectProjSql = pj.toString();
        }

        List<Object> filterBoundParams = new ArrayList<>();
        StringBuilder wherePrepared = new StringBuilder();
        StringBuilder whereSampleForAst = new StringBuilder();

        for (FilterPredicate fp : filters) {
            String qCol = dialect.quoteIdentifier(fp.field());
            if (wherePrepared.length() > 0) {
                wherePrepared.append(" AND ");
                whereSampleForAst.append(" AND ");
            }
            switch (fp.operator()) {
                case "eq" -> {
                    if (fp.value() == null) {
                        wherePrepared.append(qCol).append(" IS NULL");
                        whereSampleForAst.append(qCol).append(" IS NULL");
                    } else {
                        wherePrepared.append(qCol).append(" = ?");
                        filterBoundParams.add(fp.value());
                        whereSampleForAst.append(qCol).append(" = ").append(toAstSampleLiteral(fp.value()));
                    }
                }
                case "ne" -> {
                    if (fp.value() == null) {
                        wherePrepared.append(qCol).append(" IS NOT NULL");
                        whereSampleForAst.append(qCol).append(" IS NOT NULL");
                    } else {
                        wherePrepared.append(qCol).append(" <> ?");
                        filterBoundParams.add(fp.value());
                        whereSampleForAst.append(qCol).append(" <> ").append(toAstSampleLiteral(fp.value()));
                    }
                }
                case "gt", "gte", "lt", "lte" -> {
                    if (fp.value() == null) {
                        throw new BusinessException("A0400", "过滤算子 [" + fp.operator() + "] 参数值不能为空");
                    }
                    String sqlOp = switch (fp.operator()) {
                        case "gt" -> ">";
                        case "gte" -> ">=";
                        case "lt" -> "<";
                        default -> "<=";
                    };
                    wherePrepared.append(qCol).append(' ').append(sqlOp).append(" ?");
                    filterBoundParams.add(fp.value());
                    whereSampleForAst.append(qCol).append(' ').append(sqlOp).append(' ').append(toAstSampleLiteral(fp.value()));
                }
                case "like" -> {
                    if (fp.value() == null) {
                        throw new BusinessException("A0400", "过滤算子 [like] 参数值不能为空");
                    }
                    String likeStr = String.valueOf(fp.value());
                    wherePrepared.append(qCol).append(" LIKE ?");
                    filterBoundParams.add(likeStr);
                    whereSampleForAst.append(qCol).append(" LIKE ").append(toAstSampleLiteral(likeStr));
                }
                case "in" -> {
                    List<?> items = normalizeInValues(fp.value());
                    if (items.isEmpty() || items.size() > MAX_IN_ITEMS) {
                        throw new BusinessException("A0400", "过滤算子 [in] 元素数量须在 1~" + MAX_IN_ITEMS + " 之间");
                    }
                    wherePrepared.append(qCol).append(" IN (");
                    whereSampleForAst.append(qCol).append(" IN (");
                    for (int i = 0; i < items.size(); i++) {
                        if (i > 0) {
                            wherePrepared.append(", ");
                            whereSampleForAst.append(", ");
                        }
                        wherePrepared.append('?');
                        Object itemVal = items.get(i);
                        filterBoundParams.add(itemVal);
                        whereSampleForAst.append(toAstSampleLiteral(itemVal));
                    }
                    wherePrepared.append(')');
                    whereSampleForAst.append(')');
                }
                default -> throw new BusinessException("A0400", "不支持的动态过滤算子：" + fp.operator());
            }
        }

        StringBuilder orderSql = new StringBuilder();
        if (!orderClauses.isEmpty()) {
            orderSql.append(" ORDER BY ");
            for (int i = 0; i < orderClauses.size(); i++) {
                if (i > 0) orderSql.append(", ");
                OrderClause oc = orderClauses.get(i);
                orderSql.append(dialect.quoteIdentifier(oc.field()))
                        .append(oc.descending() ? " DESC" : " ASC");
            }
        }

        String paginationSql = buildPaginationSuffix(dbType, limit, offset);

        String wrappedPreparedSql = "SELECT " + selectProjSql + " FROM (" + baseCompiled.jdbcSql() + ") _pacer_api_src"
                + (wherePrepared.length() > 0 ? (" WHERE " + wherePrepared) : "")
                + orderSql
                + paginationSql;

        String wrappedAstSampleSql = "SELECT " + selectProjSql + " FROM (" + baseSampleSql + ") _pacer_api_src"
                + (whereSampleForAst.length() > 0 ? (" WHERE " + whereSampleForAst) : "")
                + orderSql
                + paginationSql;

        // 二次只读 AST 校验 + 敏感列侧信道盲注检测（拦截对脱敏列执行 LIKE / 区间比较 / ORDER BY 排序泄露）
        SqlQueryService.validateReadOnlySql(wrappedAstSampleSql, false, dbType);
        if (!activeRules.isEmpty()) {
            List<SqlMaskingResolver.SideChannelViolation> violations =
                    SqlMaskingResolver.detectSensitiveSideChannelViolations(wrappedAstSampleSql, dbType, dbName, activeRules);
            if (!violations.isEmpty()) {
                SqlMaskingResolver.SideChannelViolation v = violations.get(0);
                throw new BusinessException("A0403",
                        "安全拦截：禁止在动态过滤或排序中对敏感脱敏列 [" + v.column() + "] 执行侧信道探测（" + v.reason() + "）");
            }
        }

        allBoundParams.addAll(filterBoundParams);

        long startMs = clock.millis();
        List<String> outColumns = new ArrayList<>();
        List<Map<String, Object>> outRows = new ArrayList<>();
        Map<String, String> maskedColumns = new LinkedHashMap<>();
        List<SqlMaskingResolver.ResolvedMask> appliedMasks = new ArrayList<>();

        try (Connection conn = openReadPreferredConnection(inst, dbType, dbName, QUERY_TIMEOUT_SEC)) {
            boolean ro = false;
            try {
                conn.setReadOnly(true);
                ro = true;
            } catch (Exception ignored) {
            }
            try (PreparedStatement ps = conn.prepareStatement(wrappedPreparedSql)) {
                ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
                ps.setMaxRows(limit);
                for (int i = 0; i < allBoundParams.size(); i++) {
                    bindPreparedParam(ps, i + 1, allBoundParams.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    extractAndMaskRows(rs, wrappedAstSampleSql, dbType, dbName, activeRules,
                            outColumns, outRows, maskedColumns, appliedMasks);
                }
            } finally {
                if (ro) {
                    try {
                        conn.setReadOnly(false);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "动态数据服务查询执行失败：" + SqlQueryService.sanitizeDbError(ex));
        }

        String sensitivityLevel = SensitiveRowBudgetService.classifyFromResolvedMasks(appliedMasks);
        if (sensitiveRowBudgetService != null && !outRows.isEmpty()) {
            SysUser apiConsumer = SysUser.builder()
                    .id(api.getCreatedBy() != null ? api.getCreatedBy() : 0L)
                    .tenantId(normTenant(api.getTenantId()))
                    .username("data_api:" + api.getApiCode())
                    .role("API_CONSUMER")
                    .status(1)
                    .build();
            sensitiveRowBudgetService.checkAndConsume(apiConsumer, sensitivityLevel, outRows.size(), inst.getId(), dbName);
        }

        api.setCallCount((api.getCallCount() != null ? api.getCallCount() : 0L) + 1L);
        api.setUpdatedAt(nowDate());
        dataApiMapper.updateById(api);

        long durationMs = Math.max(1L, clock.millis() - startMs);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("apiId", api.getId());
        result.put("apiCode", api.getApiCode());
        result.put("pathSlug", api.getPathSlug());
        result.put("preparedSql", wrappedPreparedSql);
        result.put("boundParamCount", allBoundParams.size());
        result.put("columns", outColumns);
        result.put("rows", outRows);
        result.put("maskedColumns", maskedColumns);
        result.put("totalRows", outRows.size());
        result.put("limit", limit);
        result.put("offset", offset);
        result.put("sensitivityLevel", sensitivityLevel);
        result.put("durationMs", durationMs);
        return result;
    }

    /**
     * 轻量级只读 GraphQL 数据 API 引擎：
     * 解析 {@code query { apiSlug(where: {...}, orderBy: "col DESC", limit: 20, offset: 0) { col1 col2 } }}，
     * 严禁 {@code mutation} / {@code subscription}，每个根查询字段均复用 {@link #queryPublishedDataApiDynamic} 执行全套安全与脱敏策略。
     */
    public Map<String, Object> executePublishedDataApiGraphql(String scopeToken,
                                                              String clientIp,
                                                              String graphqlQuery,
                                                              Map<String, Object> variables) {
        List<ParsedGraphqlFieldCall> calls = parseReadOnlyGraphqlQuery(graphqlQuery, variables != null ? variables : Collections.emptyMap());
        Map<String, Object> dataNode = new LinkedHashMap<>();
        Map<String, Object> metaByField = new LinkedHashMap<>();

        for (ParsedGraphqlFieldCall call : calls) {
            List<String> realCols = new ArrayList<>();
            boolean wantsTypename = false;
            for (String f : call.selectFields()) {
                if ("__typename".equals(f)) {
                    wantsTypename = true;
                } else {
                    realCols.add(f);
                }
            }
            if (realCols.isEmpty()) {
                throw new BusinessException("A0400", "GraphQL 查询字段集合不能为空（必须显式指定至少 1 个业务字段）");
            }

            Map<String, Object> spec = new LinkedHashMap<>();
            spec.put("selectFields", realCols);
            if (call.whereMap() != null && !call.whereMap().isEmpty()) {
                spec.put("where", call.whereMap());
            }
            if (call.orderBy() != null) {
                spec.put("orderBy", call.orderBy());
            }
            if (call.limit() != null) {
                spec.put("limit", call.limit());
            }
            if (call.offset() != null) {
                spec.put("offset", call.offset());
            }
            if (call.params() != null && !call.params().isEmpty()) {
                spec.put("params", call.params());
            }

            Map<String, Object> fieldRes = queryPublishedDataApiDynamic(call.apiSlug(), scopeToken, clientIp, spec);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows = (List<Map<String, Object>>) fieldRes.getOrDefault("rows", Collections.emptyList());
            if (wantsTypename) {
                List<Map<String, Object>> enriched = new ArrayList<>(rows.size());
                for (Map<String, Object> r : rows) {
                    Map<String, Object> copy = new LinkedHashMap<>(r);
                    copy.put("__typename", call.apiSlug());
                    enriched.add(copy);
                }
                rows = enriched;
            }
            dataNode.put(call.responseAlias(), rows);

            Map<String, Object> ext = new LinkedHashMap<>();
            ext.put("pathSlug", call.apiSlug());
            ext.put("totalRows", fieldRes.get("totalRows"));
            ext.put("maskedColumns", fieldRes.get("maskedColumns"));
            ext.put("durationMs", fieldRes.get("durationMs"));
            metaByField.put(call.responseAlias(), ext);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("data", dataNode);
        response.put("extensions", Map.of("fields", metaByField));
        return response;
    }

    /**
     * 纯函数只读 GraphQL 词法/递归下降解析器（严格拦截 mutation/subscription/内省滥用与非法标识符）。
     */
    public static List<ParsedGraphqlFieldCall> parseReadOnlyGraphqlQuery(String graphqlQuery,
                                                                         Map<String, Object> variables) {
        if (graphqlQuery == null || graphqlQuery.isBlank()) {
            throw new BusinessException("A0400", "GraphQL 查询语句不能为空");
        }
        if (graphqlQuery.length() > 16_384) {
            throw new BusinessException("A0400", "GraphQL 查询长度超出安全上限");
        }
        GraphqlTokenizer tok = new GraphqlTokenizer(graphqlQuery, variables != null ? variables : Collections.emptyMap());
        tok.skipWhitespaceAndComments();
        if (tok.eof()) {
            throw new BusinessException("A0400", "GraphQL 查询内容为空");
        }

        // 检查顶层操作类型关键字（默认匿名 { ... } 或显式 query Name($v: Type) { ... }）
        if (tok.peekChar() != '{') {
            String opKeyword = tok.readIdentifier("操作类型");
            if ("mutation".equalsIgnoreCase(opKeyword)) {
                throw new BusinessException("A0403", "安全拦截：GraphQL 数据服务接口仅支持只读 query 查询，严禁执行 mutation 写操作");
            }
            if ("subscription".equalsIgnoreCase(opKeyword)) {
                throw new BusinessException("A0403", "安全拦截：GraphQL 数据服务接口不支持 subscription 操作");
            }
            if ("fragment".equalsIgnoreCase(opKeyword)) {
                throw new BusinessException("A0400", "不支持顶层 fragment 定义，请直接列出查询字段");
            }
            if (!"query".equalsIgnoreCase(opKeyword)) {
                throw new BusinessException("A0400", "未知的 GraphQL 顶层操作关键字：" + opKeyword);
            }
            tok.skipWhitespaceAndComments();
            // 可选操作名
            if (!tok.eof() && isIdentStart(tok.peekChar())) {
                tok.readIdentifier("查询操作名");
                tok.skipWhitespaceAndComments();
            }
            // 可选变量声明列表 ($a: Int, $b: String = "x")
            if (!tok.eof() && tok.peekChar() == '(') {
                tok.skipBalancedParens();
                tok.skipWhitespaceAndComments();
            }
        }

        tok.expectChar('{');
        List<ParsedGraphqlFieldCall> calls = new ArrayList<>();

        while (true) {
            tok.skipWhitespaceAndComments();
            if (tok.eof()) {
                throw new BusinessException("A0400", "GraphQL 查询缺少闭合花括号 '}'");
            }
            if (tok.peekChar() == '}') {
                tok.nextChar();
                break;
            }

            String firstName = tok.readSlugOrIdent("接口标识或字段别名");
            tok.skipWhitespaceAndComments();
            String alias = firstName;
            String slugName = firstName;
            if (!tok.eof() && tok.peekChar() == ':') {
                tok.nextChar();
                tok.skipWhitespaceAndComments();
                slugName = tok.readSlugOrIdent("数据服务接口 pathSlug");
                tok.skipWhitespaceAndComments();
            }

            if (slugName.startsWith("__")) {
                throw new BusinessException("A0403", "安全拦截：已禁用 GraphQL 全库结构内省查询（" + slugName + "）");
            }
            String normSlug = slugToKebabOrSnake(slugName);
            if (!SAFE_SLUG.matcher(normSlug).matches()) {
                throw new BusinessException("A0400", "非法的 GraphQL 目标接口标识：" + slugName);
            }

            Map<String, Object> args = Collections.emptyMap();
            if (!tok.eof() && tok.peekChar() == '(') {
                args = tok.readArgumentList();
                tok.skipWhitespaceAndComments();
            }

            List<String> selectionFields = tok.readSelectionSet();
            if (selectionFields.isEmpty()) {
                throw new BusinessException("A0400", "GraphQL 接口 [" + normSlug + "] 必须指定返回字段集合 { col1 col2 }");
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> whereMap = (args.get("where") instanceof Map<?, ?> wm)
                    ? (Map<String, Object>) wm
                    : ((args.get("filters") instanceof Map<?, ?> fm) ? (Map<String, Object>) fm : Collections.emptyMap());
            @SuppressWarnings("unchecked")
            Map<String, Object> paramsMap = (args.get("params") instanceof Map<?, ?> pm)
                    ? (Map<String, Object>) pm
                    : Collections.emptyMap();
            Object orderBy = args.get("orderBy");
            Integer limit = args.get("limit") != null ? parseIntOrDefault(args.get("limit"), DEFAULT_API_LIMIT) : null;
            Integer offset = args.get("offset") != null ? parseIntOrDefault(args.get("offset"), 0) : null;

            calls.add(new ParsedGraphqlFieldCall(alias, normSlug, selectionFields, whereMap, orderBy, limit, offset, paramsMap));
            if (calls.size() > 10) {
                throw new BusinessException("A0400", "单次 GraphQL 请求最多包含 10 个根接口查询");
            }
        }

        tok.skipWhitespaceAndComments();
        if (!tok.eof()) {
            throw new BusinessException("A0400", "GraphQL 查询在根对象结束后存在多余内容（禁止单请求拼接多操作或 mutation）");
        }
        if (calls.isEmpty()) {
            throw new BusinessException("A0400", "GraphQL 查询未指定任何数据服务接口");
        }
        return calls;
    }

    // =========================================================================
    // 2. 企业级出站事件 Webhook（SSRF 校验 + AES-GCM 密文密钥 + HMAC-SHA256 签名 + 重试与死信重放）
    // =========================================================================

    public List<Map<String, Object>> listWebhooks(SysUser user, Boolean includeDisabled) {
        requireUser(user);
        QueryWrapper<DataChangeWebhook> qw = new QueryWrapper<DataChangeWebhook>()
                .eq("tenant_id", currentTenant(user))
                .orderByDesc("updated_at")
                .orderByDesc("id")
                .last("LIMIT 200");
        if (!Boolean.TRUE.equals(includeDisabled)) {
            qw.eq("enabled", 1);
        }
        List<DataChangeWebhook> rows = webhookMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (DataChangeWebhook w : rows) {
                out.add(toWebhookView(w));
            }
        }
        return out;
    }

    public Map<String, Object> saveWebhook(SysUser user, Map<String, Object> req) {
        requireUser(user);
        if (req == null) {
            throw new BusinessException("A0400", "Webhook 配置参数不能为空");
        }
        String title = safeObjStr(req.get("title"));
        String targetUrl = safeObjStr(req.get("targetUrl"));
        if (title.isEmpty()) {
            throw new BusinessException("A0400", "Webhook 订阅名称不能为空");
        }
        // 强制 SSRF 出口安全校验（拦截回环、内网网段、云元数据 169.254.169.254 与非 HTTPS）
        outboundUrlValidator.validateOrThrow(targetUrl);

        String tenantId = currentTenant(user);
        Long id = parseLong(req.get("id"));
        Date now = nowDate();

        String rawTopics = safeObjStr(req.get("eventTopics"));
        if (rawTopics.isEmpty()) {
            rawTopics = "ticket.executed,data_api.invoked,quality.failed,pii.found,shard.rollout,cdc.lag";
        }
        String normalizedTopics = normalizeTopicsCsv(rawTopics);
        String customHeadersJson = normalizeCustomHeadersJson(req.get("customHeaders") != null
                ? req.get("customHeaders") : req.get("customHeadersJson"));
        int retryMax = req.get("retryMax") != null
                ? Math.max(1, Math.min(parseIntOrDefault(req.get("retryMax"), 3), 5))
                : 3;
        int enabled = (req.get("enabled") == null || Boolean.TRUE.equals(parseBool(req.get("enabled")))) ? 1 : 0;

        DataChangeWebhook entity;
        boolean isNew;
        String generatedPlainSecret = null;

        if (id != null) {
            entity = requireWebhook(user, id);
            isNew = false;
        } else {
            entity = new DataChangeWebhook();
            entity.setTenantId(tenantId);
            String code = safeObjStr(req.get("webhookCode"));
            if (code.isEmpty()) {
                code = "wh_" + Long.toHexString(clock.millis()) + "_" + generateRandomHex(3);
            }
            if (!SAFE_WEBHOOK_CODE.matcher(code).matches()) {
                throw new BusinessException("A0400", "webhookCode 仅允许字母、数字、下划线与连字符（2~64位）");
            }
            entity.setWebhookCode(code);
            entity.setSuccessCount(0L);
            entity.setFailureCount(0L);
            entity.setCreatedAt(now);
            isNew = true;
        }

        String suppliedSecret = safeObjStr(req.get("hmacSecret"));
        if (!suppliedSecret.isEmpty()) {
            entity.setHmacSecretEnc(encryptWebhookSecret(suppliedSecret));
        } else if (isNew) {
            generatedPlainSecret = "whsec_" + generateRandomHex(16);
            entity.setHmacSecretEnc(encryptWebhookSecret(generatedPlainSecret));
        }

        entity.setTitle(truncate(title, 160));
        entity.setEventTopics(truncate(normalizedTopics, 255));
        entity.setTargetUrl(truncate(targetUrl.trim(), 512));
        entity.setCustomHeadersJson(customHeadersJson);
        entity.setRetryMax(retryMax);
        entity.setEnabled(enabled);
        entity.setUpdatedAt(now);

        if (isNew) {
            webhookMapper.insert(entity);
        } else {
            webhookMapper.updateById(entity);
        }

        Map<String, Object> view = toWebhookView(entity);
        if (generatedPlainSecret != null) {
            view.put("generatedHmacSecret", generatedPlainSecret);
        }
        return view;
    }

    public Map<String, Object> deleteWebhook(SysUser user, Long webhookId) {
        requireUser(user);
        DataChangeWebhook entity = requireWebhook(user, webhookId);
        webhookMapper.deleteById(entity.getId());
        return Map.of("deleted", true, "id", entity.getId(), "webhookCode", entity.getWebhookCode());
    }

    public Map<String, Object> testWebhook(SysUser user, Long webhookId, Map<String, Object> customPayload) {
        requireUser(user);
        DataChangeWebhook webhook = requireWebhook(user, webhookId);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ping", true);
        payload.put("webhookCode", webhook.getWebhookCode());
        payload.put("triggeredBy", user.getUsername());
        if (customPayload != null) {
            payload.putAll(customPayload);
        }
        return deliverSingleWebhook(webhook, "webhook.ping", payload, false);
    }

    /**
     * 按租户与主题广播触发所有已启用且订阅该主题的出站 Webhook。
     */
    public Map<String, Object> triggerWebhookEvent(String tenantId, String topic, Map<String, Object> payload) {
        String normTenant = normTenant(tenantId);
        String normTopic = (topic == null || topic.isBlank()) ? "system.event" : topic.trim().toLowerCase(Locale.ROOT);

        List<DataChangeWebhook> candidates = webhookMapper.selectList(new QueryWrapper<DataChangeWebhook>()
                .eq("tenant_id", normTenant)
                .eq("enabled", 1)
                .last("LIMIT 100"));

        List<Map<String, Object>> deliveries = new ArrayList<>();
        int deliveredOk = 0;
        int failedCount = 0;

        if (candidates != null) {
            for (DataChangeWebhook wh : candidates) {
                if (!matchesWebhookTopic(wh.getEventTopics(), normTopic)) {
                    continue;
                }
                Map<String, Object> dRes = deliverSingleWebhook(wh, normTopic,
                        payload != null ? payload : Collections.emptyMap(), false);
                deliveries.add(dRes);
                if (Boolean.TRUE.equals(dRes.get("delivered"))) {
                    deliveredOk++;
                } else {
                    failedCount++;
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", normTenant);
        out.put("topic", normTopic);
        out.put("matchedWebhooks", deliveries.size());
        out.put("succeeded", deliveredOk);
        out.put("failed", failedCount);
        out.put("deliveries", deliveries);
        return out;
    }

    /**
     * 重放指定 Webhook 最近一次失败的死信载荷（{@code last_dead_letter_json}）。
     */
    public Map<String, Object> replayDeadLetter(SysUser user, Long webhookId) {
        requireUser(user);
        DataChangeWebhook webhook = requireWebhook(user, webhookId);
        if (webhook.getLastDeadLetterJson() == null || webhook.getLastDeadLetterJson().isBlank()) {
            throw new BusinessException("A0400", "该 Webhook 当前没有待重放的死信记录");
        }
        Map<String, Object> deadLetter = parseMap(webhook.getLastDeadLetterJson());
        String topic = safeObjStr(deadLetter.get("topic"));
        if (topic.isEmpty()) {
            topic = "webhook.dead_letter_replay";
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (deadLetter.get("payload") instanceof Map<?, ?> pm)
                ? new LinkedHashMap<>((Map<String, Object>) pm)
                : new LinkedHashMap<>(deadLetter);
        payload.put("_replayedBy", user.getUsername());
        payload.put("_replayedAt", Instant.ofEpochMilli(clock.millis()).toString());

        return deliverSingleWebhook(webhook, topic, payload, true);
    }

    private Map<String, Object> deliverSingleWebhook(DataChangeWebhook webhook,
                                                     String topic,
                                                     Map<String, Object> payload,
                                                     boolean isDeadLetterReplay) {
        // 投递前再次强制执行 SSRF 校验（防 DNS 重绑定与存量脏 URL）
        outboundUrlValidator.validateOrThrow(webhook.getTargetUrl());

        String deliveryId = "dlv_" + generateRandomHex(12);
        long timestampSec = clock.millis() / 1000L;

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("deliveryId", deliveryId);
        envelope.put("event", topic);
        envelope.put("tenantId", normTenant(webhook.getTenantId()));
        envelope.put("timestamp", timestampSec);
        envelope.put("replay", isDeadLetterReplay);
        envelope.put("data", payload);
        String jsonBody = toJson(envelope);

        String plainSecret = decryptWebhookSecret(webhook.getHmacSecretEnc());
        String signatureHeader = !plainSecret.isEmpty() ? signWebhookPayload(plainSecret, jsonBody) : "";

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=UTF-8");
        headers.put(HEADER_EVENT, topic);
        headers.put(HEADER_DELIVERY, deliveryId);
        headers.put(HEADER_TIMESTAMP, String.valueOf(timestampSec));
        if (!signatureHeader.isEmpty()) {
            headers.put(HEADER_SIGNATURE_256, signatureHeader);
        }
        Map<String, String> customHeaders = parseSafeCustomHeaders(webhook.getCustomHeadersJson());
        headers.putAll(customHeaders);

        int maxAttempts = webhook.getRetryMax() != null ? Math.max(1, Math.min(webhook.getRetryMax(), 5)) : 3;
        int attempts = 0;
        int lastStatus = 0;
        String lastError = null;
        boolean success = false;

        while (attempts < maxAttempts) {
            attempts++;
            try {
                lastStatus = webhookPoster.post(webhook.getTargetUrl(), jsonBody, headers);
                if (lastStatus >= 200 && lastStatus < 300) {
                    success = true;
                    lastError = null;
                    break;
                }
                lastError = "目标端点返回非成功状态码 HTTP " + lastStatus;
                // 4xx 客户端错误（除 408/429 外）无需重复重试
                if (lastStatus >= 400 && lastStatus < 500 && lastStatus != 408 && lastStatus != 429) {
                    break;
                }
            } catch (Exception ex) {
                lastStatus = 0;
                lastError = truncate(ex.getMessage() != null ? ex.getMessage() : "网络连接失败", 240);
            }
        }

        Date now = nowDate();
        webhook.setLastStatusCode(lastStatus);
        webhook.setLastTriggeredAt(now);
        webhook.setUpdatedAt(now);

        if (success) {
            webhook.setSuccessCount((webhook.getSuccessCount() != null ? webhook.getSuccessCount() : 0L) + 1L);
            if (isDeadLetterReplay) {
                webhook.setLastDeadLetterJson(null);
            }
        } else {
            webhook.setFailureCount((webhook.getFailureCount() != null ? webhook.getFailureCount() : 0L) + 1L);
            Map<String, Object> dlq = new LinkedHashMap<>();
            dlq.put("deliveryId", deliveryId);
            dlq.put("topic", topic);
            dlq.put("failedAt", Instant.ofEpochMilli(clock.millis()).toString());
            dlq.put("attempts", attempts);
            dlq.put("lastStatusCode", lastStatus);
            dlq.put("error", lastError);
            dlq.put("payload", payload);
            webhook.setLastDeadLetterJson(toJson(dlq));
        }
        webhookMapper.updateById(webhook);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("webhookId", webhook.getId());
        out.put("webhookCode", webhook.getWebhookCode());
        out.put("deliveryId", deliveryId);
        out.put("topic", topic);
        out.put("delivered", success);
        out.put("attempts", attempts);
        out.put("statusCode", lastStatus);
        out.put("signatureHeader", signatureHeader);
        out.put("replay", isDeadLetterReplay);
        if (!success) {
            out.put("error", lastError);
        }
        return out;
    }

    public static String signWebhookPayload(String secret, String jsonBody) {
        if (secret == null || secret.isEmpty()) return "";
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal((jsonBody == null ? "" : jsonBody).getBytes(StandardCharsets.UTF_8));
            return "sha256=" + toHex(raw);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    public static boolean verifyWebhookSignature(String secret, String jsonBody, String signatureHeader) {
        if (secret == null || secret.isEmpty() || signatureHeader == null || !signatureHeader.startsWith("sha256=")) {
            return false;
        }
        String expected = signWebhookPayload(secret, jsonBody);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signatureHeader.trim().getBytes(StandardCharsets.UTF_8));
    }

    // =========================================================================
    // 3. 事务自动回滚沙盒 SQL 单元测试框架（conn.setAutoCommit(false) + finally rollback）
    // =========================================================================

    public List<SqlUnitTestCase> listSqlUnitTests(SysUser user, String suiteName, Long instanceId) {
        requireUser(user);
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
        }
        QueryWrapper<SqlUnitTestCase> qw = new QueryWrapper<SqlUnitTestCase>()
                .eq("tenant_id", currentTenant(user))
                .orderByAsc("suite_name")
                .orderByAsc("id")
                .last("LIMIT 500");
        if (suiteName != null && !suiteName.isBlank()) {
            qw.eq("suite_name", suiteName.trim());
        }
        if (instanceId != null) {
            qw.eq("instance_id", instanceId);
        }
        List<SqlUnitTestCase> list = sqlUnitTestMapper.selectList(qw);
        return list != null ? list : Collections.emptyList();
    }

    public SqlUnitTestCase saveSqlUnitTest(SysUser user, Map<String, Object> req) {
        requireUser(user);
        if (req == null) {
            throw new BusinessException("A0400", "SQL 单元测试配置不能为空");
        }
        String suiteName = safeObjStr(req.get("suiteName"));
        if (suiteName.isEmpty()) suiteName = "default-suite";
        String caseName = safeObjStr(req.get("caseName"));
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = JdbcUrlSecurityValidator.validateDbName(safeObjStr(req.get("dbName")));
        String setupSql = req.get("setupSql") != null ? String.valueOf(req.get("setupSql")).trim() : "";
        String actSql = req.get("actSql") != null ? String.valueOf(req.get("actSql")).trim() : "";
        String assertionMode = normalizeTestAssertionMode(safeObjStr(req.get("assertionMode")));

        if (caseName.isEmpty()) {
            throw new BusinessException("A0400", "测试用例名称 caseName 不能为空");
        }
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定目标数据库实例 instanceId");
        }
        if (dbName.isEmpty()) {
            throw new BusinessException("A0400", "必须指定目标数据库名称 dbName");
        }
        if (actSql.isEmpty()) {
            throw new BusinessException("A0400", "待测执行 SQL (actSql) 不能为空");
        }
        rejectForbiddenTestStatements(setupSql);
        rejectForbiddenTestStatements(actSql);

        dbInstanceService.requireInstanceAccess(instanceId, user);

        String expectedJson;
        Object rawExp = req.get("expectedJson") != null ? req.get("expectedJson") : req.get("expected");
        if (rawExp == null) {
            expectedJson = "";
        } else if (rawExp instanceof String s) {
            expectedJson = s.trim();
        } else {
            expectedJson = toJson(rawExp);
        }

        String tenantId = currentTenant(user);
        Long id = parseLong(req.get("id"));
        SqlUnitTestCase entity;
        boolean isNew;

        if (id != null) {
            entity = sqlUnitTestMapper.selectOne(new QueryWrapper<SqlUnitTestCase>()
                    .eq("id", id)
                    .eq("tenant_id", tenantId)
                    .last("LIMIT 1"));
            if (entity == null) {
                throw new BusinessException("A0404", "指定的 SQL 单元测试用例不存在");
            }
            isNew = false;
        } else {
            entity = new SqlUnitTestCase();
            entity.setTenantId(tenantId);
            entity.setCreatedAt(nowDate());
            isNew = true;
        }

        entity.setSuiteName(truncate(suiteName, 128));
        entity.setCaseName(truncate(caseName, 160));
        entity.setInstanceId(instanceId);
        entity.setDbName(truncate(dbName, 128));
        entity.setSetupSql(setupSql.isEmpty() ? null : setupSql);
        entity.setActSql(actSql);
        entity.setAssertionMode(assertionMode);
        entity.setExpectedJson(expectedJson);

        if (isNew) {
            sqlUnitTestMapper.insert(entity);
        } else {
            sqlUnitTestMapper.updateById(entity);
        }
        return entity;
    }

    /**
     * 在强制手动事务与 {@code finally { conn.rollback(); }} 沙盒中逐条运行 SQL 单元测试套件（零脏写落库）。
     */
    public Map<String, Object> runSqlUnitTestSuite(SysUser user, String suiteName, Long instanceId) {
        List<SqlUnitTestCase> cases = listSqlUnitTests(user, suiteName, instanceId);
        if (cases.isEmpty()) {
            throw new BusinessException("A0404", "未找到匹配的 SQL 单元测试用例");
        }

        List<Map<String, Object>> caseResults = new ArrayList<>(cases.size());
        int passed = 0;
        int failed = 0;
        int errors = 0;
        long suiteStartMs = clock.millis();

        for (SqlUnitTestCase tc : cases) {
            DbInstance inst = dbInstanceService.requireInstanceAccess(tc.getInstanceId(), user);
            String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
            String safeDb = JdbcUrlSecurityValidator.validateDbName(tc.getDbName());
            String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, inst.getJdbcUrl(), safeDb);
            String pwd = dbInstanceService.resolvePassword(inst);

            long caseStartMs = clock.millis();
            String status;
            String message;
            boolean rolledBack = false;

            try {
                rejectForbiddenTestStatements(tc.getSetupSql());
                rejectForbiddenTestStatements(tc.getActSql());

                try (Connection conn = targetDataSourceManager.getConnection(inst, jdbcUrl, inst.getUsername(), pwd, QUERY_TIMEOUT_SEC)) {
                    boolean prevAutoCommit = true;
                    try {
                        prevAutoCommit = conn.getAutoCommit();
                    } catch (Exception ignored) {
                    }
                    conn.setAutoCommit(false);
                    try {
                        // 1. 执行前置数据夹具 setupSql（同一未提交事务内）
                        if (tc.getSetupSql() != null && !tc.getSetupSql().isBlank()) {
                            List<String> setupStmts = SqlSplitUtils.split(tc.getSetupSql(), dbType);
                            try (Statement setupSt = conn.createStatement()) {
                                setupSt.setQueryTimeout(QUERY_TIMEOUT_SEC);
                                for (String sSql : setupStmts) {
                                    if (sSql != null && !sSql.isBlank()) {
                                        setupSt.execute(sSql);
                                    }
                                }
                            }
                        }

                        // 2. 执行被测 actSql 并根据 assertionMode 判定
                        AssertionEval eval = executeAndEvaluateActSql(conn, tc.getActSql(), tc.getAssertionMode(), tc.getExpectedJson());
                        status = eval.passed() ? "PASSED" : "FAILED";
                        message = eval.message();
                    } finally {
                        try {
                            conn.rollback();
                            rolledBack = true;
                        } catch (Exception rbEx) {
                            log.warn("SQL 单元测试事务回滚异常 case={}: {}", tc.getCaseName(), rbEx.getMessage());
                        }
                        try {
                            conn.setAutoCommit(prevAutoCommit);
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (BusinessException be) {
                status = "ERROR";
                message = be.getMessage();
            } catch (Exception ex) {
                status = "ERROR";
                message = "执行异常：" + SqlQueryService.sanitizeDbError(ex);
            }

            long durationMs = Math.max(1L, clock.millis() - caseStartMs);
            if ("PASSED".equals(status)) passed++;
            else if ("FAILED".equals(status)) failed++;
            else errors++;

            tc.setLastStatus(status);
            tc.setLastDurationMs(durationMs);
            tc.setLastMessage(truncate(message, 1000));
            tc.setLastRunAt(nowDate());
            sqlUnitTestMapper.updateById(tc);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", tc.getId());
            item.put("suiteName", tc.getSuiteName());
            item.put("caseName", tc.getCaseName());
            item.put("assertionMode", tc.getAssertionMode());
            item.put("status", status);
            item.put("durationMs", durationMs);
            item.put("message", message);
            item.put("transactionRolledBack", rolledBack);
            caseResults.add(item);
        }

        long totalDurationMs = Math.max(1L, clock.millis() - suiteStartMs);
        String effectiveSuiteName = (suiteName != null && !suiteName.isBlank())
                ? suiteName.trim()
                : cases.get(0).getSuiteName();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("suiteName", effectiveSuiteName);
        out.put("totalCases", cases.size());
        out.put("passedCases", passed);
        out.put("passed", passed);
        out.put("passedCount", passed);
        out.put("failedCases", failed);
        out.put("errorCases", errors);
        out.put("failed", failed + errors);
        out.put("failedCount", failed + errors);
        out.put("allPassed", failed == 0 && errors == 0);
        out.put("totalDurationMs", totalDurationMs);
        out.put("rolledBackAll", true);
        out.put("results", caseResults);
        out.put("junitXml", renderJunitXml(effectiveSuiteName, cases));
        return out;
    }

    private record AssertionEval(boolean passed, String message) {
    }

    private AssertionEval executeAndEvaluateActSql(Connection conn,
                                                   String actSql,
                                                   String rawMode,
                                                   String expectedJson) throws SQLException {
        String mode = normalizeTestAssertionMode(rawMode);
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(QUERY_TIMEOUT_SEC);
            st.setMaxRows(10_000);
            boolean hasResultSet = st.execute(actSql);

            if ("NO_ERROR".equals(mode)) {
                return new AssertionEval(true, "语句在事务沙盒中无错误执行并通过回滚校验");
            }

            int rowCount = 0;
            Object firstScalar = null;
            boolean gotFirstCell = false;

            if (hasResultSet) {
                try (ResultSet rs = st.getResultSet()) {
                    ResultSetMetaData md = rs.getMetaData();
                    int cols = md != null ? md.getColumnCount() : 0;
                    while (rs.next()) {
                        rowCount++;
                        if (!gotFirstCell && cols >= 1) {
                            firstScalar = rs.getObject(1);
                            gotFirstCell = true;
                        }
                    }
                }
            } else {
                rowCount = Math.max(0, st.getUpdateCount());
                firstScalar = rowCount;
                gotFirstCell = true;
            }

            return switch (mode) {
                case "ZERO_ROWS" -> rowCount == 0
                        ? new AssertionEval(true, "断言通过：返回 0 行")
                        : new AssertionEval(false, "断言失败：期望 0 行，实际返回 " + rowCount + " 行");
                case "NOT_EMPTY" -> rowCount > 0
                        ? new AssertionEval(true, "断言通过：返回非空结果集（" + rowCount + " 行）")
                        : new AssertionEval(false, "断言失败：期望至少 1 行，实际返回 0 行");
                case "EXPECTED_ROW_COUNT" -> {
                    long expectedCount = extractExpectedLong(expectedJson, 0L);
                    yield rowCount == expectedCount
                            ? new AssertionEval(true, "断言通过：行数匹配 " + expectedCount)
                            : new AssertionEval(false, "断言失败：期望行数 " + expectedCount + "，实际行数 " + rowCount);
                }
                case "EXPECTED_SCALAR" -> {
                    String expectedVal = extractExpectedScalarString(expectedJson);
                    String actualVal = gotFirstCell && firstScalar != null ? String.valueOf(firstScalar).trim() : "NULL";
                    boolean match = scalarsMatch(expectedVal, actualVal);
                    yield match
                            ? new AssertionEval(true, "断言通过：标量值匹配 [" + actualVal + "]")
                            : new AssertionEval(false, "断言失败：期望标量 [" + expectedVal + "]，实际标量 [" + actualVal + "]");
                }
                default -> new AssertionEval(true, "执行完成");
            };
        }
    }

    // =========================================================================
    // 4. CI/CD 标准报告导出：SARIF 2.1.0 JSON 与 JUnit XML
    // =========================================================================

    /**
     * 对输入 SQL 脚本运行语法树审核规则，导出符合 OASIS 标准的 {@code SARIF 2.1.0} JSON 结构。
     */
    public Map<String, Object> exportLintSarif210(SysUser user,
                                                  String sql,
                                                  String dbType,
                                                  String sourceUri) {
        requireUser(user);
        String safeSql = sql != null ? sql : "";
        String normDbType = (dbType == null || dbType.isBlank()) ? "mysql" : dbType.trim().toLowerCase(Locale.ROOT);
        String artifactUri = sanitizeArtifactUri(sourceUri);

        SqlAuditRuleEngine.AuditReport report;
        if (sqlAuditRuleEngine != null) {
            try {
                report = sqlAuditRuleEngine.evaluate(safeSql, normDbType, "PROD");
            } catch (Exception ex) {
                report = new SqlAuditRuleEngine(null).evaluateWithRules(safeSql, normDbType, buildDefaultCiAuditRules());
            }
        } else {
            report = new SqlAuditRuleEngine(null).evaluateWithRules(safeSql, normDbType, buildDefaultCiAuditRules());
        }

        List<SqlAuditRuleEngine.RuleViolation> violations =
                report.getViolations() != null ? report.getViolations() : Collections.emptyList();

        List<Integer> statementStartLines = computeStatementStartLines(safeSql);

        Map<String, Integer> ruleIndexByCode = new LinkedHashMap<>();
        List<Map<String, Object>> driverRules = new ArrayList<>();
        List<Map<String, Object>> sarifResults = new ArrayList<>();

        for (SqlAuditRuleEngine.RuleViolation v : violations) {
            String ruleCode = (v.getRuleCode() != null && !v.getRuleCode().isBlank()) ? v.getRuleCode() : "SQL_AUDIT_RULE";
            String sarifLevel = mapSeverityToSarifLevel(v.getSeverity());

            Integer ruleIdx = ruleIndexByCode.get(ruleCode);
            if (ruleIdx == null) {
                ruleIdx = driverRules.size();
                ruleIndexByCode.put(ruleCode, ruleIdx);

                Map<String, Object> ruleObj = new LinkedHashMap<>();
                ruleObj.put("id", ruleCode);
                ruleObj.put("name", v.getRuleName() != null ? v.getRuleName() : ruleCode);
                ruleObj.put("shortDescription", Map.of("text", v.getRuleName() != null ? v.getRuleName() : ruleCode));
                if (v.getFixSuggestion() != null && !v.getFixSuggestion().isBlank()) {
                    ruleObj.put("help", Map.of("text", v.getFixSuggestion()));
                }
                ruleObj.put("defaultConfiguration", Map.of("level", sarifLevel));
                ruleObj.put("properties", Map.of("category", v.getCategory() != null ? v.getCategory() : "SQL"));
                driverRules.add(ruleObj);
            }

            int stmtIdx = Math.max(1, v.getStatementIndex());
            int startLine = stmtIdx <= statementStartLines.size()
                    ? statementStartLines.get(stmtIdx - 1)
                    : 1;

            Map<String, Object> region = new LinkedHashMap<>();
            region.put("startLine", startLine);
            region.put("startColumn", 1);
            if (v.getSqlSnippet() != null && !v.getSqlSnippet().isBlank()) {
                region.put("snippet", Map.of("text", v.getSqlSnippet()));
            }

            Map<String, Object> physicalLocation = new LinkedHashMap<>();
            physicalLocation.put("artifactLocation", Map.of("uri", artifactUri));
            physicalLocation.put("region", region);

            String msgText = v.getMessage() != null ? v.getMessage() : ruleCode;
            if (v.getFixSuggestion() != null && !v.getFixSuggestion().isBlank()) {
                msgText = msgText + " 修复建议：" + v.getFixSuggestion();
            }

            Map<String, Object> resultItem = new LinkedHashMap<>();
            resultItem.put("ruleId", ruleCode);
            resultItem.put("ruleIndex", ruleIdx);
            resultItem.put("level", sarifLevel);
            resultItem.put("message", Map.of("text", msgText));
            resultItem.put("locations", List.of(Map.of("physicalLocation", physicalLocation)));
            sarifResults.add(resultItem);
        }

        Map<String, Object> driver = new LinkedHashMap<>();
        driver.put("name", "PacerSqlAudit");
        driver.put("fullName", "稳骥 Pacer 企业级 SQL 规范与安全审核引擎");
        driver.put("semanticVersion", "0.10.28");
        driver.put("informationUri", "https://fwpt.cn/pacer");
        driver.put("rules", driverRules);

        Map<String, Object> run = new LinkedHashMap<>();
        run.put("tool", Map.of("driver", driver));
        run.put("invocations", List.of(Map.of(
                "executionSuccessful", true,
                "endTimeUtc", Instant.ofEpochMilli(clock.millis()).toString()
        )));
        run.put("results", sarifResults);

        Map<String, Object> sarif = new LinkedHashMap<>();
        sarif.put("$schema", SARIF_210_SCHEMA);
        sarif.put("version", "2.1.0");
        sarif.put("runs", List.of(run));
        return sarif;
    }

    /**
     * 导出指定套件的 SQL 单元测试标准 {@code JUnit XML} 报告（供流水线测试门禁直接解析）。
     */
    public String exportUnitTestsJunitXml(SysUser user, String suiteName) {
        List<SqlUnitTestCase> cases = listSqlUnitTests(user, suiteName, null);
        String effectiveSuite = (suiteName != null && !suiteName.isBlank()) ? suiteName.trim() : "pacer-sql-unit-tests";
        return renderJunitXml(effectiveSuite, cases);
    }

    public static String renderJunitXml(String suiteName, List<SqlUnitTestCase> cases) {
        List<SqlUnitTestCase> safeCases = cases != null ? cases : Collections.emptyList();
        String safeSuite = (suiteName == null || suiteName.isBlank()) ? "pacer-sql-unit-tests" : suiteName.trim();

        int failures = 0;
        int errors = 0;
        int skipped = 0;
        long totalMs = 0L;

        for (SqlUnitTestCase tc : safeCases) {
            if (tc.getLastDurationMs() != null && tc.getLastDurationMs() > 0) {
                totalMs += tc.getLastDurationMs();
            }
            String st = tc.getLastStatus() != null ? tc.getLastStatus().toUpperCase(Locale.ROOT) : "";
            if ("FAILED".equals(st)) failures++;
            else if ("ERROR".equals(st)) errors++;
            else if (!"PASSED".equals(st)) skipped++;
        }

        StringBuilder xml = new StringBuilder(2048);
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        xml.append("<testsuite name=\"").append(escapeXml(safeSuite))
                .append("\" tests=\"").append(safeCases.size())
                .append("\" failures=\"").append(failures)
                .append("\" errors=\"").append(errors)
                .append("\" skipped=\"").append(skipped)
                .append("\" time=\"").append(formatSeconds(totalMs))
                .append("\">\n");

        for (SqlUnitTestCase tc : safeCases) {
            String clsName = (tc.getSuiteName() != null && !tc.getSuiteName().isBlank()) ? tc.getSuiteName() : safeSuite;
            String caseName = (tc.getCaseName() != null && !tc.getCaseName().isBlank()) ? tc.getCaseName() : ("case_" + tc.getId());
            long durMs = tc.getLastDurationMs() != null ? Math.max(0L, tc.getLastDurationMs()) : 0L;
            String st = tc.getLastStatus() != null ? tc.getLastStatus().toUpperCase(Locale.ROOT) : "";
            String msg = tc.getLastMessage() != null ? tc.getLastMessage() : "";

            xml.append("  <testcase classname=\"").append(escapeXml(clsName))
                    .append("\" name=\"").append(escapeXml(caseName))
                    .append("\" time=\"").append(formatSeconds(durMs)).append("\">");
            if ("FAILED".equals(st)) {
                xml.append("\n    <failure message=\"").append(escapeXml(msg))
                        .append("\" type=\"SqlAssertionFailure\">")
                        .append(escapeXml(msg)).append("</failure>\n  ");
            } else if ("ERROR".equals(st)) {
                xml.append("\n    <error message=\"").append(escapeXml(msg))
                        .append("\" type=\"SqlExecutionError\">")
                        .append(escapeXml(msg)).append("</error>\n  ");
            } else if (!"PASSED".equals(st)) {
                xml.append("\n    <skipped message=\"尚未执行\"/>\n  ");
            }
            xml.append("</testcase>\n");
        }
        xml.append("</testsuite>");
        return xml.toString();
    }

    // =========================================================================
    // GraphQL 轻量词法分析器与动态过滤辅助方法
    // =========================================================================

    private static final class GraphqlTokenizer {
        private final String src;
        private final Map<String, Object> vars;
        private int pos = 0;

        GraphqlTokenizer(String src, Map<String, Object> vars) {
            this.src = src;
            this.vars = vars;
        }

        boolean eof() {
            return pos >= src.length();
        }

        char peekChar() {
            return src.charAt(pos);
        }

        char nextChar() {
            return src.charAt(pos++);
        }

        void skipWhitespaceAndComments() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == ',') {
                    pos++;
                } else if (c == '#') {
                    while (pos < src.length() && src.charAt(pos) != '\n') {
                        pos++;
                    }
                } else {
                    break;
                }
            }
        }

        void expectChar(char expected) {
            skipWhitespaceAndComments();
            if (eof() || src.charAt(pos) != expected) {
                throw new BusinessException("A0400", "GraphQL 语法错误：期望字符 '" + expected + "'");
            }
            pos++;
        }

        String readIdentifier(String label) {
            skipWhitespaceAndComments();
            if (eof() || !isIdentStart(src.charAt(pos))) {
                throw new BusinessException("A0400", "GraphQL 语法错误：缺少有效的" + label);
            }
            int start = pos++;
            while (pos < src.length() && isIdentPart(src.charAt(pos))) {
                pos++;
            }
            return src.substring(start, pos);
        }

        String readSlugOrIdent(String label) {
            skipWhitespaceAndComments();
            if (eof() || !(isIdentStart(src.charAt(pos)))) {
                throw new BusinessException("A0400", "GraphQL 语法错误：缺少有效的" + label);
            }
            int start = pos++;
            while (pos < src.length() && (isIdentPart(src.charAt(pos)) || src.charAt(pos) == '-')) {
                pos++;
            }
            return src.substring(start, pos);
        }

        void skipBalancedParens() {
            expectChar('(');
            int depth = 1;
            while (!eof() && depth > 0) {
                char c = nextChar();
                if (c == '"') {
                    skipQuotedContent();
                } else if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                }
            }
            if (depth != 0) {
                throw new BusinessException("A0400", "GraphQL 变量声明括号未闭合");
            }
        }

        Map<String, Object> readArgumentList() {
            expectChar('(');
            Map<String, Object> args = new LinkedHashMap<>();
            while (true) {
                skipWhitespaceAndComments();
                if (eof()) {
                    throw new BusinessException("A0400", "GraphQL 参数列表缺少闭合 ')'");
                }
                if (peekChar() == ')') {
                    pos++;
                    break;
                }
                String argName = readIdentifier("参数名");
                expectChar(':');
                Object argVal = readValue(0);
                args.put(argName, argVal);
            }
            return args;
        }

        Object readValue(int depth) {
            if (depth > 8) {
                throw new BusinessException("A0400", "GraphQL 输入参数嵌套层级超过安全上限");
            }
            skipWhitespaceAndComments();
            if (eof()) {
                throw new BusinessException("A0400", "GraphQL 参数值意外结束");
            }
            char c = peekChar();
            if (c == '{') {
                pos++;
                Map<String, Object> obj = new LinkedHashMap<>();
                while (true) {
                    skipWhitespaceAndComments();
                    if (eof()) throw new BusinessException("A0400", "GraphQL 输入对象缺少 '}'");
                    if (peekChar() == '}') {
                        pos++;
                        break;
                    }
                    String key = readIdentifier("输入对象属性名");
                    expectChar(':');
                    obj.put(key, readValue(depth + 1));
                }
                return obj;
            }
            if (c == '[') {
                pos++;
                List<Object> list = new ArrayList<>();
                while (true) {
                    skipWhitespaceAndComments();
                    if (eof()) throw new BusinessException("A0400", "GraphQL 数组参数缺少 ']'");
                    if (peekChar() == ']') {
                        pos++;
                        break;
                    }
                    list.add(readValue(depth + 1));
                    if (list.size() > MAX_IN_ITEMS) {
                        throw new BusinessException("A0400", "GraphQL 数组元素数量超过上限 " + MAX_IN_ITEMS);
                    }
                }
                return list;
            }
            if (c == '"') {
                return readStringLiteral();
            }
            if (c == '$') {
                pos++;
                String varName = readIdentifier("变量名");
                if (!vars.containsKey(varName)) {
                    throw new BusinessException("A0400", "GraphQL 变量 [$" + varName + "] 未在 variables 中传入");
                }
                return vars.get(varName);
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                return readNumberLiteral();
            }
            String token = readIdentifier("常量或枚举值");
            if ("true".equals(token)) return Boolean.TRUE;
            if ("false".equals(token)) return Boolean.FALSE;
            if ("null".equals(token)) return null;
            return token;
        }

        String readStringLiteral() {
            pos++; // skip opening "
            StringBuilder sb = new StringBuilder();
            while (!eof()) {
                char c = nextChar();
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (eof()) break;
                    char esc = nextChar();
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        default -> sb.append(esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new BusinessException("A0400", "GraphQL 字符串字面量未闭合引号");
        }

        void skipQuotedContent() {
            while (!eof()) {
                char c = nextChar();
                if (c == '"') return;
                if (c == '\\' && !eof()) pos++;
            }
        }

        Number readNumberLiteral() {
            int start = pos;
            if (src.charAt(pos) == '-') pos++;
            boolean isFloat = false;
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' && !isFloat) {
                    isFloat = true;
                    pos++;
                } else {
                    break;
                }
            }
            String numStr = src.substring(start, pos);
            try {
                return isFloat ? new BigDecimal(numStr) : Long.valueOf(numStr);
            } catch (NumberFormatException e) {
                throw new BusinessException("A0400", "GraphQL 数值格式非法：" + numStr);
            }
        }

        List<String> readSelectionSet() {
            expectChar('{');
            List<String> fields = new ArrayList<>();
            while (true) {
                skipWhitespaceAndComments();
                if (eof()) throw new BusinessException("A0400", "GraphQL 字段选择集缺少闭合 '}'");
                if (peekChar() == '}') {
                    pos++;
                    break;
                }
                if (peekChar() == '.') {
                    throw new BusinessException("A0400", "轻量只读 GraphQL 数据接口不支持片段展开 (...)");
                }
                String col = readIdentifier("返回字段名");
                skipWhitespaceAndComments();
                if (!eof() && peekChar() == ':') {
                    pos++;
                    col = readIdentifier("真实列字段名");
                    skipWhitespaceAndComments();
                }
                if (!eof() && (peekChar() == '(' || peekChar() == '{')) {
                    throw new BusinessException("A0400", "数据服务行字段 [" + col + "] 不支持嵌套子对象查询");
                }
                fields.add(col);
            }
            return fields;
        }
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    private static String slugToKebabOrSnake(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static Set<String> extractAllowedColumnsFromBaseSql(String sampleSql, String dbType, String dbName) {
        try {
            List<NextGenGovernanceService.ExtractedColumnEdge> edges =
                    NextGenGovernanceService.extractColumnLineageFromSql(sampleSql, dbType, dbName, "API", "base");
            Set<String> cols = new LinkedHashSet<>();
            for (NextGenGovernanceService.ExtractedColumnEdge e : edges) {
                if ("*".equals(e.targetColumn()) || "*".equals(e.sourceColumn())) {
                    return Collections.emptySet(); // 包含通配符时由严格标识符正则把关
                }
                if (e.targetColumn() != null && !e.targetColumn().isBlank()) {
                    cols.add(e.targetColumn().trim().toLowerCase(Locale.ROOT));
                }
            }
            return cols;
        } catch (Exception ignored) {
            return Collections.emptySet();
        }
    }

    private static void validateWhitelistedColumn(String col, Set<String> explicitAllowedLower, String label) {
        if (col == null || !SAFE_IDENTIFIER.matcher(col.trim()).matches()) {
            throw new BusinessException("A0400", "安全拦截：" + label + " [" + col + "] 包含非法字符，仅允许标准字段标识符");
        }
        String lower = col.trim().toLowerCase(Locale.ROOT);
        if (FORBIDDEN_SQL_KEYWORDS_AS_COL.contains(lower)) {
            throw new BusinessException("A0400", "安全拦截：" + label + " [" + col + "] 为保留 SQL 关键字");
        }
        if (explicitAllowedLower != null && !explicitAllowedLower.isEmpty() && !explicitAllowedLower.contains(lower)) {
            throw new BusinessException("A0400", "字段 [" + col + "] 不在当前数据服务接口允许暴露的字段白名单中");
        }
    }

    private static List<String> parseSelectFields(Object rawSelect, Set<String> explicitAllowedLower) {
        if (rawSelect == null) return Collections.emptyList();
        List<String> rawItems = new ArrayList<>();
        if (rawSelect instanceof Collection<?> col) {
            for (Object o : col) {
                if (o != null) rawItems.add(String.valueOf(o).trim());
            }
        } else {
            String s = String.valueOf(rawSelect).trim();
            if (s.isEmpty() || "*".equals(s)) return Collections.emptyList();
            for (String part : s.split(",")) {
                if (!part.trim().isEmpty()) rawItems.add(part.trim());
            }
        }
        List<String> validated = new ArrayList<>();
        for (String item : rawItems) {
            if ("*".equals(item)) return Collections.emptyList();
            validateWhitelistedColumn(item, explicitAllowedLower, "查询投影字段");
            validated.add(item);
        }
        return validated;
    }

    @SuppressWarnings("unchecked")
    private static List<FilterPredicate> parseFilterPredicates(Object rawFilters, Set<String> explicitAllowedLower) {
        if (rawFilters == null) return Collections.emptyList();
        List<FilterPredicate> out = new ArrayList<>();

        if (rawFilters instanceof List<?> list) {
            for (Object elem : list) {
                if (!(elem instanceof Map<?, ?> m)) {
                    throw new BusinessException("A0400", "动态过滤条件列表元素必须为对象 {field, op, value}");
                }
                String field = safeObjStr(m.get("field") != null ? m.get("field") : m.get("column"));
                validateWhitelistedColumn(field, explicitAllowedLower, "过滤字段");
                String op = normalizeFilterOperator(safeObjStr(m.get("op") != null ? m.get("op") : m.get("operator")));
                out.add(new FilterPredicate(field, op, m.get("value")));
            }
            return out;
        }

        if (rawFilters instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String field = safeObjStr(entry.getKey());
                validateWhitelistedColumn(field, explicitAllowedLower, "过滤字段");
                Object val = entry.getValue();
                if (val instanceof Map<?, ?> opMap) {
                    if (opMap.isEmpty()) {
                        throw new BusinessException("A0400", "字段 [" + field + "] 过滤算子对象不能为空");
                    }
                    for (Map.Entry<?, ?> opEntry : opMap.entrySet()) {
                        String op = normalizeFilterOperator(safeObjStr(opEntry.getKey()));
                        out.add(new FilterPredicate(field, op, opEntry.getValue()));
                    }
                } else if (val instanceof String strVal && hasPostgrestOperatorPrefix(strVal)) {
                    int dot = strVal.indexOf('.');
                    String op = normalizeFilterOperator(strVal.substring(0, dot));
                    String rhs = strVal.substring(dot + 1);
                    Object parsedRhs = "in".equals(op) ? parsePostgrestInList(rhs) : coerceScalarString(rhs);
                    out.add(new FilterPredicate(field, op, parsedRhs));
                } else {
                    out.add(new FilterPredicate(field, "eq", val));
                }
            }
            return out;
        }
        throw new BusinessException("A0400", "动态过滤条件 filters 格式不合法");
    }

    private static boolean hasPostgrestOperatorPrefix(String s) {
        int dot = s.indexOf('.');
        if (dot <= 1 || dot > 6) return false;
        String prefix = s.substring(0, dot).toLowerCase(Locale.ROOT);
        return Set.of("eq", "ne", "neq", "gt", "gte", "lt", "lte", "in", "like", "ilike").contains(prefix);
    }

    private static List<Object> parsePostgrestInList(String rhs) {
        String clean = rhs.trim();
        if (clean.startsWith("(") && clean.endsWith(")") && clean.length() >= 2) {
            clean = clean.substring(1, clean.length() - 1);
        }
        List<Object> items = new ArrayList<>();
        for (String tok : clean.split(",")) {
            String t = tok.trim();
            if (!t.isEmpty()) items.add(coerceScalarString(t));
        }
        return items;
    }

    private static Object coerceScalarString(String s) {
        if ("null".equalsIgnoreCase(s)) return null;
        if (s.matches("^-?\\d+$")) {
            try { return Long.parseLong(s); } catch (NumberFormatException ignored) {}
        }
        if (s.matches("^-?\\d+\\.\\d+$")) {
            try { return new BigDecimal(s); } catch (NumberFormatException ignored) {}
        }
        return s;
    }

    private static String normalizeFilterOperator(String rawOp) {
        String op = rawOp == null ? "" : rawOp.trim().toLowerCase(Locale.ROOT);
        return switch (op) {
            case "eq", "=" -> "eq";
            case "ne", "neq", "!=", "<>" -> "ne";
            case "gt", ">" -> "gt";
            case "gte", ">=" -> "gte";
            case "lt", "<" -> "lt";
            case "lte", "<=" -> "lte";
            case "in" -> "in";
            case "like", "ilike" -> "like";
            default -> throw new BusinessException("A0400",
                    "安全拦截：不支持的动态过滤算子 [" + rawOp + "]，仅允许 eq/ne/gt/gte/lt/lte/in/like");
        };
    }

    private static List<OrderClause> parseOrderByClauses(Object rawOrderBy, Set<String> explicitAllowedLower) {
        if (rawOrderBy == null) return Collections.emptyList();
        List<OrderClause> out = new ArrayList<>();
        if (rawOrderBy instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    String f = safeObjStr(m.get("field") != null ? m.get("field") : m.get("column"));
                    validateWhitelistedColumn(f, explicitAllowedLower, "排序字段");
                    String dir = safeObjStr(m.get("dir") != null ? m.get("dir") : m.get("direction"));
                    out.add(new OrderClause(f, "DESC".equalsIgnoreCase(dir)));
                } else if (item != null) {
                    out.addAll(parseOrderByString(String.valueOf(item), explicitAllowedLower));
                }
            }
            return out;
        }
        return parseOrderByString(String.valueOf(rawOrderBy), explicitAllowedLower);
    }

    private static List<OrderClause> parseOrderByString(String raw, Set<String> explicitAllowedLower) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) return Collections.emptyList();
        List<OrderClause> out = new ArrayList<>();
        for (String seg : trimmed.split(",")) {
            String s = seg.trim();
            if (s.isEmpty()) continue;
            boolean desc = false;
            String col;
            if (s.startsWith("-")) {
                desc = true;
                col = s.substring(1).trim();
            } else if (s.contains(":")) {
                String[] parts = s.split(":", 2);
                col = parts[0].trim();
                String dir = parts[1].trim().toUpperCase(Locale.ROOT);
                if (!"ASC".equals(dir) && !"DESC".equals(dir)) {
                    throw new BusinessException("A0400", "排序方向仅允许 ASC 或 DESC");
                }
                desc = "DESC".equals(dir);
            } else {
                String[] parts = s.split("\\s+");
                if (parts.length > 2) {
                    throw new BusinessException("A0400", "安全拦截：排序子句格式不合法：" + s);
                }
                col = parts[0].trim();
                if (parts.length == 2) {
                    String dir = parts[1].trim().toUpperCase(Locale.ROOT);
                    if (!"ASC".equals(dir) && !"DESC".equals(dir)) {
                        throw new BusinessException("A0400", "排序方向仅允许 ASC 或 DESC");
                    }
                    desc = "DESC".equals(dir);
                }
            }
            validateWhitelistedColumn(col, explicitAllowedLower, "排序字段");
            out.add(new OrderClause(col, desc));
        }
        return out;
    }

    private static List<?> normalizeInValues(Object raw) {
        if (raw instanceof List<?> list) {
            return list;
        }
        if (raw instanceof Collection<?> col) {
            return new ArrayList<>(col);
        }
        if (raw != null && raw.getClass().isArray()) {
            int len = java.lang.reflect.Array.getLength(raw);
            List<Object> list = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                list.add(java.lang.reflect.Array.get(raw, i));
            }
            return list;
        }
        if (raw != null) {
            return List.of(raw);
        }
        return Collections.emptyList();
    }

    private static String buildPaginationSuffix(String dbType, int limit, int offset) {
        if ("oracle".equals(dbType)) {
            return " OFFSET " + offset + " ROWS FETCH NEXT " + limit + " ROWS ONLY";
        }
        if ("sqlserver".equals(dbType) || "mssql".equals(dbType)) {
            return " OFFSET " + offset + " ROWS FETCH NEXT " + limit + " ROWS ONLY";
        }
        return " LIMIT " + limit + (offset > 0 ? (" OFFSET " + offset) : "");
    }

    private static String replacePreparedPlaceholdersForAst(String jdbcSql, List<Object> values) {
        if (values == null || values.isEmpty()) return jdbcSql;
        StringBuilder sb = new StringBuilder(jdbcSql.length() + 32);
        int vIdx = 0;
        boolean inQuote = false;
        for (int i = 0; i < jdbcSql.length(); i++) {
            char c = jdbcSql.charAt(i);
            if (c == '\'') {
                inQuote = !inQuote;
                sb.append(c);
            } else if (c == '?' && !inQuote && vIdx < values.size()) {
                sb.append(toAstSampleLiteral(values.get(vIdx++)));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String toAstSampleLiteral(Object val) {
        if (val == null) return "NULL";
        if (val instanceof Number || val instanceof Boolean) {
            return String.valueOf(val);
        }
        return "'1'";
    }

    private void extractAndMaskRows(ResultSet rs,
                                    String sqlForAst,
                                    String dbType,
                                    String dbName,
                                    List<DataMaskingRule> activeRules,
                                    List<String> columns,
                                    List<Map<String, Object>> rows,
                                    Map<String, String> maskedColumns,
                                    List<SqlMaskingResolver.ResolvedMask> appliedMasks) throws SQLException {
        ResultSetMetaData metaData = rs.getMetaData();
        int colCount = metaData != null ? metaData.getColumnCount() : 0;
        List<SqlMaskingResolver.ResultColumnMeta> colMetas = new ArrayList<>(colCount);

        for (int i = 1; i <= colCount; i++) {
            String label = safeRsMeta(metaData, i, true);
            String origCol = safeRsMeta(metaData, i, false);
            String origTable = "";
            String origSchema = "";
            try { origTable = safeStr(metaData.getTableName(i)); } catch (Exception ignored) {}
            try {
                String s = safeStr(metaData.getSchemaName(i));
                origSchema = !s.isEmpty() ? s : safeStr(metaData.getCatalogName(i));
            } catch (Exception ignored) {}
            String display = !label.isEmpty() ? label : (!origCol.isEmpty() ? origCol : ("col_" + i));
            columns.add(display);
            colMetas.add(new SqlMaskingResolver.ResultColumnMeta(display, origCol, origTable, origSchema));
        }

        Map<Integer, SqlMaskingResolver.ResolvedMask> resolvedMasks = (activeRules == null || activeRules.isEmpty())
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
                String roUrl = JdbcUrlSecurityValidator.withDatabase(dbType, inst.getReadOnlyJdbcUrl().trim(), dbName);
                return targetDataSourceManager.getConnection(inst, roUrl, inst.getUsername(), pwd, timeoutSec);
            } catch (Exception ignored) {
            }
        }
        String url = JdbcUrlSecurityValidator.withDatabase(dbType, inst.getJdbcUrl(), dbName);
        return targetDataSourceManager.getConnection(inst, url, inst.getUsername(), pwd, timeoutSec);
    }

    private void enforceQpsWindow(Long apiKey, int qpsLimit) {
        long now = clock.millis();
        long cutoff = now - 1000L;
        ArrayDeque<Long> window = dynamicApiRateWindows.computeIfAbsent(apiKey, k -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst() <= cutoff) {
                window.pollFirst();
            }
            if (window.size() >= qpsLimit) {
                throw new BusinessException("A0429", "请求频率超限：当前数据服务接口 QPS 上限为 " + qpsLimit + " 次/秒");
            }
            window.addLast(now);
        }
    }

    // =========================================================================
    // Webhook / SQL 单元测试 / SARIF 内部辅助方法
    // =========================================================================

    private DataChangeWebhook requireWebhook(SysUser user, Long webhookId) {
        if (webhookId == null) {
            throw new BusinessException("A0400", "Webhook ID 不能为空");
        }
        DataChangeWebhook entity = webhookMapper.selectOne(new QueryWrapper<DataChangeWebhook>()
                .eq("id", webhookId)
                .eq("tenant_id", currentTenant(user))
                .last("LIMIT 1"));
        if (entity == null) {
            throw new BusinessException("A0404", "指定的 Webhook 订阅不存在");
        }
        return entity;
    }

    private Map<String, Object> toWebhookView(DataChangeWebhook w) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", w.getId());
        m.put("tenantId", w.getTenantId());
        m.put("webhookCode", w.getWebhookCode());
        m.put("title", w.getTitle());
        m.put("eventTopics", w.getEventTopics());
        m.put("targetUrl", w.getTargetUrl());
        m.put("hasHmacSecret", w.getHmacSecretEnc() != null && !w.getHmacSecretEnc().isBlank());
        m.put("customHeaders", parseSafeCustomHeaders(w.getCustomHeadersJson()));
        m.put("retryMax", w.getRetryMax());
        m.put("enabled", w.getEnabled());
        m.put("successCount", w.getSuccessCount());
        m.put("failureCount", w.getFailureCount());
        m.put("lastStatusCode", w.getLastStatusCode());
        m.put("hasDeadLetter", w.getLastDeadLetterJson() != null && !w.getLastDeadLetterJson().isBlank());
        m.put("lastDeadLetter", parseMap(w.getLastDeadLetterJson()));
        m.put("lastTriggeredAt", w.getLastTriggeredAt());
        m.put("createdAt", w.getCreatedAt());
        m.put("updatedAt", w.getUpdatedAt());
        return m;
    }

    private String encryptWebhookSecret(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        if (dbCredentialCrypto != null) {
            return dbCredentialCrypto.encrypt(plain);
        }
        throw new IllegalStateException("密钥加密组件未就绪，禁止明文存储 Webhook HMAC 密钥");
    }

    private String decryptWebhookSecret(String cipherText) {
        if (cipherText == null || cipherText.isBlank()) return "";
        if (dbCredentialCrypto != null) {
            return dbCredentialCrypto.decrypt(cipherText);
        }
        throw new IllegalStateException("密钥解密组件未就绪，无法读取 Webhook HMAC 密钥");
    }

    private static boolean matchesWebhookTopic(String configuredCsv, String eventTopic) {
        if (configuredCsv == null || configuredCsv.isBlank()) return false;
        for (String t : configuredCsv.split("[,;\\s]+")) {
            String cand = t.trim().toLowerCase(Locale.ROOT);
            if (cand.isEmpty()) continue;
            if ("*".equals(cand) || cand.equals(eventTopic)) return true;
            if (cand.endsWith(".*") && eventTopic.startsWith(cand.substring(0, cand.length() - 1))) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeTopicsCsv(String raw) {
        List<String> topics = new ArrayList<>();
        for (String tok : raw.split("[,;\\s]+")) {
            String t = tok.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty() && t.matches("^[a-z0-9_.*-]{2,64}$")) {
                topics.add(t);
            }
        }
        if (topics.isEmpty()) {
            throw new BusinessException("A0400", "eventTopics 至少包含 1 个合法事件主题");
        }
        return String.join(",", topics);
    }

    private String normalizeCustomHeadersJson(Object rawHeaders) {
        if (rawHeaders == null) return "{}";
        Map<String, Object> parsed;
        if (rawHeaders instanceof Map<?, ?> m) {
            parsed = new LinkedHashMap<>();
            m.forEach((k, v) -> parsed.put(String.valueOf(k), v));
        } else {
            String s = String.valueOf(rawHeaders).trim();
            if (s.isEmpty()) return "{}";
            parsed = parseMap(s);
        }
        Map<String, String> clean = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : parsed.entrySet()) {
            String k = e.getKey() != null ? e.getKey().trim() : "";
            String v = e.getValue() != null ? String.valueOf(e.getValue()).trim() : "";
            if (k.isEmpty()) continue;
            if (!SAFE_HEADER_NAME.matcher(k).matches() || PROTECTED_HTTP_HEADERS.contains(k.toLowerCase(Locale.ROOT))) {
                throw new BusinessException("A0400", "自定义请求头名称不合法或属于系统保护头：" + k);
            }
            if (v.indexOf('\r') >= 0 || v.indexOf('\n') >= 0 || v.length() > 512) {
                throw new BusinessException("A0400", "自定义请求头值禁止包含换行符或超长内容");
            }
            clean.put(k, v);
        }
        return toJson(clean);
    }

    private Map<String, String> parseSafeCustomHeaders(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        if (json == null || json.isBlank()) return out;
        Map<String, Object> raw = parseMap(json);
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String k = e.getKey() != null ? e.getKey().trim() : "";
            String v = e.getValue() != null ? String.valueOf(e.getValue()).trim() : "";
            if (SAFE_HEADER_NAME.matcher(k).matches()
                    && !PROTECTED_HTTP_HEADERS.contains(k.toLowerCase(Locale.ROOT))
                    && v.indexOf('\r') < 0 && v.indexOf('\n') < 0) {
                out.put(k, v);
            }
        }
        return out;
    }

    private static int defaultPostWebhookHttp(String targetUrl, String jsonBody, Map<String, String> headers) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(8000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                conn.setRequestProperty(h.getKey(), h.getValue());
            }
        }
        byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }
        try {
            return conn.getResponseCode();
        } finally {
            conn.disconnect();
        }
    }

    private static String normalizeTestAssertionMode(String raw) {
        String up = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "EXPECTED_SCALAR", "EXPECTED_ROW_COUNT", "ZERO_ROWS", "NOT_EMPTY", "NO_ERROR" -> up;
            case "" -> "EXPECTED_SCALAR";
            default -> throw new BusinessException("A0400",
                    "不支持的单元测试断言模式 [" + raw + "]，仅支持 EXPECTED_SCALAR / EXPECTED_ROW_COUNT / ZERO_ROWS / NOT_EMPTY / NO_ERROR");
        };
    }

    private static void rejectForbiddenTestStatements(String sql) {
        if (sql == null || sql.isBlank()) return;
        Matcher m = FORBIDDEN_TEST_DDL.matcher(sql);
        if (m.find()) {
            throw new BusinessException("A0403",
                    "安全拦截：SQL 单元测试事务沙盒禁止包含隐式提交或高危系统指令 [" + m.group() + "]");
        }
    }

    private long extractExpectedLong(String expectedJson, long fallback) {
        if (expectedJson == null || expectedJson.isBlank()) return fallback;
        String trimmed = expectedJson.trim();
        if (trimmed.matches("^-?\\d+$")) {
            return Long.parseLong(trimmed);
        }
        Map<String, Object> m = parseMap(trimmed);
        Object cand = m.get("rowCount") != null ? m.get("rowCount")
                : (m.get("value") != null ? m.get("value") : m.get("expected"));
        if (cand != null) {
            return Long.parseLong(String.valueOf(cand).trim());
        }
        return fallback;
    }

    private String extractExpectedScalarString(String expectedJson) {
        if (expectedJson == null || expectedJson.isBlank()) return "";
        String trimmed = expectedJson.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            Map<String, Object> m = parseMap(trimmed);
            Object cand = m.containsKey("value") ? m.get("value")
                    : (m.containsKey("scalar") ? m.get("scalar") : m.get("expected"));
            return cand == null ? "NULL" : String.valueOf(cand).trim();
        }
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static boolean scalarsMatch(String expected, String actual) {
        if (Objects.equals(expected, actual)) return true;
        if (expected != null && actual != null && expected.equalsIgnoreCase(actual)
                && ("true".equalsIgnoreCase(expected) || "false".equalsIgnoreCase(expected) || "null".equalsIgnoreCase(expected))) {
            return true;
        }
        try {
            BigDecimal eNum = new BigDecimal(expected);
            BigDecimal aNum = new BigDecimal(actual);
            return eNum.compareTo(aNum) == 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static List<SqlAuditRule> buildDefaultCiAuditRules() {
        return List.of(
                SqlAuditRule.builder().ruleCode("DML_NO_WHERE").ruleName("禁止无 WHERE 条件的 UPDATE/DELETE")
                        .category("DML").severity("BLOCK").enabled(1).builtIn(1)
                        .fixSuggestion("请补充精确的 WHERE 主键或业务过滤条件。").build(),
                SqlAuditRule.builder().ruleCode("DML_WHERE_ALWAYS_TRUE").ruleName("禁止 WHERE 1=1 恒真全表变更")
                        .category("DML").severity("BLOCK").enabled(1).builtIn(1)
                        .fixSuggestion("请移除恒真条件并限定有效业务过滤谓词。").build(),
                SqlAuditRule.builder().ruleCode("DDL_FORBID_DROP_DATABASE").ruleName("严禁 DROP DATABASE")
                        .category("DDL").severity("BLOCK").enabled(1).builtIn(1)
                        .fixSuggestion("严禁在脚本中删除数据库。").build(),
                SqlAuditRule.builder().ruleCode("DDL_FORBID_DROP_TABLE").ruleName("生产禁止直接 DROP TABLE")
                        .category("DDL").severity("BLOCK").enabled(1).builtIn(1)
                        .fixSuggestion("请改用重命名归档过渡策略。").build(),
                SqlAuditRule.builder().ruleCode("DDL_FORBID_TRUNCATE").ruleName("禁止 TRUNCATE TABLE")
                        .category("DDL").severity("BLOCK").enabled(1).builtIn(1)
                        .fixSuggestion("请评估受控分批清理方案。").build(),
                SqlAuditRule.builder().ruleCode("SEC_FORBID_GRANT_REVOKE").ruleName("禁止权限账号直接变更")
                        .category("SECURITY").severity("BLOCK").enabled(1).builtIn(1)
                        .fixSuggestion("请通过平台账号治理流程申请授权。").build(),
                SqlAuditRule.builder().ruleCode("SEC_FORBID_OUTFILE_LOAD").ruleName("禁止高危文件导入导出语句")
                        .category("SECURITY").severity("BLOCK").enabled(1).builtIn(1)
                        .fixSuggestion("请移除 INTO OUTFILE / LOAD DATA 语句。").build(),
                SqlAuditRule.builder().ruleCode("DQL_FORBID_SELECT_STAR").ruleName("不建议使用 SELECT *")
                        .category("DQL").severity("WARN").enabled(1).builtIn(1)
                        .fixSuggestion("请显式列出查询所需字段。").build(),
                SqlAuditRule.builder().ruleCode("PERF_FORBID_LEADING_WILDCARD").ruleName("避免左模糊 LIKE '%...'")
                        .category("PERF").severity("WARN").enabled(1).builtIn(1)
                        .fixSuggestion("请改用右前缀匹配或全文检索索引。").build(),
                SqlAuditRule.builder().ruleCode("PERF_FORBID_ORDER_BY_RAND").ruleName("禁止 ORDER BY RAND()")
                        .category("PERF").severity("WARN").enabled(1).builtIn(1)
                        .fixSuggestion("请在业务层基于主键范围随机采样。").build(),
                SqlAuditRule.builder().ruleCode("DML_INSERT_REQUIRE_COLUMNS").ruleName("INSERT 须显式声明列名")
                        .category("DML").severity("WARN").enabled(1).builtIn(1)
                        .fixSuggestion("请在 INSERT INTO tbl (col1, col2) 中列出目标字段。").build(),
                SqlAuditRule.builder().ruleCode("DDL_ALTER_DROP_COLUMN").ruleName("谨慎删除表字段")
                        .category("DDL").severity("WARN").enabled(1).builtIn(1)
                        .fixSuggestion("删除列前请先运行字段级爆炸半径评估。").build()
        );
    }

    private static String mapSeverityToSarifLevel(String severity) {
        if ("BLOCK".equalsIgnoreCase(severity) || "ERROR".equalsIgnoreCase(severity)) {
            return "error";
        }
        if ("WARN".equalsIgnoreCase(severity) || "WARNING".equalsIgnoreCase(severity)) {
            return "warning";
        }
        return "note";
    }

    private static String sanitizeArtifactUri(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return "sql/migration.sql";
        }
        String u = rawUri.trim().replace('\\', '/');
        while (u.startsWith("/")) {
            u = u.substring(1);
        }
        if (u.contains("..")) {
            u = u.replace("..", "_");
        }
        return u.isEmpty() ? "sql/migration.sql" : truncate(u, 256);
    }

    private static List<Integer> computeStatementStartLines(String sql) {
        List<Integer> lines = new ArrayList<>();
        if (sql == null || sql.isEmpty()) {
            lines.add(1);
            return lines;
        }
        int line = 1;
        boolean awaitingStmtStart = true;
        boolean inSingleQuote = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (awaitingStmtStart && !Character.isWhitespace(c)) {
                lines.add(line);
                awaitingStmtStart = false;
            }
            if (c == '\'' && (i == 0 || sql.charAt(i - 1) != '\\')) {
                inSingleQuote = !inSingleQuote;
            } else if (c == ';' && !inSingleQuote) {
                awaitingStmtStart = true;
            } else if (c == '\n') {
                line++;
            }
        }
        if (lines.isEmpty()) {
            lines.add(1);
        }
        return lines;
    }

    private static void bindPreparedParam(PreparedStatement ps, int index, Object value) throws SQLException {
        if (value == null) ps.setObject(index, null);
        else if (value instanceof BigDecimal bd) ps.setBigDecimal(index, bd);
        else if (value instanceof Long l) ps.setLong(index, l);
        else if (value instanceof Integer i) ps.setInt(index, i);
        else if (value instanceof Double d) ps.setDouble(index, d);
        else if (value instanceof Boolean b) ps.setBoolean(index, b);
        else ps.setString(index, String.valueOf(value));
    }

    private static String safeRsMeta(ResultSetMetaData md, int idx, boolean label) {
        try {
            String v = label ? md.getColumnLabel(idx) : md.getColumnName(idx);
            return v != null ? v.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static String stripTrailingSemicolons(String sql) {
        if (sql == null) return "";
        String s = sql.trim();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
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

    private static String generateRandomHex(int numBytes) {
        byte[] b = new byte[numBytes];
        SECURE_RANDOM.nextBytes(b);
        return toHex(b);
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String formatSeconds(long ms) {
        return String.format(Locale.ROOT, "%.3f", Math.max(0L, ms) / 1000.0d);
    }

    private static String escapeXml(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                default -> {
                    if (c >= 0x20 || c == '\n' || c == '\r' || c == '\t') {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String safeObjStr(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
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
        } catch (NumberFormatException e) {
            throw new BusinessException("A0400", "参数数值格式非法：" + s);
        }
    }

    private static int parseIntOrDefault(Object v, int def) {
        if (v == null) return def;
        if (v instanceof Number n) return n.intValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return def;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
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
