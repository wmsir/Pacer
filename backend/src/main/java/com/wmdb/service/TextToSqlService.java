package com.wmdb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.AiModelConfigDTO.ProviderDetail;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SysUser;
import com.wmdb.security.AiSqlSanitizer;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.OutboundUrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 受控自然语言转只读 SQL 服务（P4）
 * <p>
 * 1. 严格校验当前用户的目标数据库实例访问权限；
 * 2. 仅提取授权范围内最多 12 张表的 DDL 与字段元数据构造提示词，绝不向模型传递任何业务数据行；
 * 3. 复用已配置的 AI 大模型端点与出口安全策略（支持内网私有化模型锁），未配置密钥时自动降级为本地确定性规则生成；
 * 4. 对所有生成结果强制执行只读 SQL 语法校验与脱敏列防侧信道校验，任何写语句或敏感列猜解均失败封闭拦截。
 * </p>
 */
@Slf4j
@Service
public class TextToSqlService {

    public static final int MAX_SCHEMA_TABLES = 12;
    public static final int MAX_PROMPT_LENGTH = 2000;
    public static final String MODE_AI_MODEL = "AI_MODEL";
    public static final String MODE_HEURISTIC_FALLBACK = "HEURISTIC_FALLBACK";

    private static final Pattern LIMIT_HINT_PATTERN =
            Pattern.compile("(?i)(?:top|limit|前|最新|最近|最多|返回)\\s*(\\d{1,4})");
    private static final Pattern COUNT_INTENT_PATTERN =
            Pattern.compile("(?i)(?:count|总数|多少条|多少个|数量|统计条数|行数|总计)");
    private static final Pattern RECENT_INTENT_PATTERN =
            Pattern.compile("(?i)(?:最新|最近|倒序|latest|recent|newest)");

    private final AiConfigService aiConfigService;
    private final OutboundUrlValidator outboundUrlValidator;
    private final DbInstanceService dbInstanceService;
    private final DataMaskingRuleService dataMaskingRuleService;
    private final ObjectMapper objectMapper;
    private final RestTemplate sharedRestTemplate;
    private final AuditChainService auditChainService;

    @Autowired
    public TextToSqlService(AiConfigService aiConfigService,
                            OutboundUrlValidator outboundUrlValidator,
                            DbInstanceService dbInstanceService,
                            @Autowired(required = false) DataMaskingRuleService dataMaskingRuleService,
                            ObjectMapper objectMapper,
                            @Lazy @Autowired(required = false) AuditChainService auditChainService) {
        this.aiConfigService = aiConfigService;
        this.outboundUrlValidator = outboundUrlValidator;
        this.dbInstanceService = dbInstanceService;
        this.dataMaskingRuleService = dataMaskingRuleService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.sharedRestTemplate = new RestTemplate(OutboundUrlValidator.createNoRedirectRequestFactory(5000, 30000));
        this.auditChainService = auditChainService;
    }

    /**
     * 基于授权表 DDL 元数据（零业务行）生成并双重安全校验只读 SQL。
     */
    public Map<String, Object> generateReadOnlySql(SysUser user, Long instanceId, String dbName,
                                                   List<String> tableNames, String naturalLanguagePrompt) {
        if (user == null || !StringUtils.hasText(user.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例不能为空");
        }
        if (naturalLanguagePrompt == null || naturalLanguagePrompt.isBlank()) {
            throw new BusinessException("A0400", "请输入自然语言查询意图描述");
        }
        String cleanPrompt = AiSqlSanitizer.scrubFreeTextForLlm(naturalLanguagePrompt.trim());
        if (cleanPrompt.length() > MAX_PROMPT_LENGTH) {
            throw new BusinessException("A0400", "自然语言查询描述长度不能超过 " + MAX_PROMPT_LENGTH + " 字符");
        }

        // 1. 强制校验实例访问权限
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String rawDb = StringUtils.hasText(dbName) ? dbName.trim() : instance.getDatabaseName();
        String safeDb = StringUtils.hasText(rawDb) ? JdbcUrlSecurityValidator.validateDbName(rawDb) : "default";

        List<String> warnings = new ArrayList<>();

        // 2. 收集最多 12 张授权表的纯结构元数据（ZERO business rows!）
        List<String> selectedTables = resolveTargetTables(instanceId, safeDb, tableNames, warnings);
        Map<String, List<Map<String, Object>>> schemaColumns = new LinkedHashMap<>();
        Map<String, String> schemaDdls = new LinkedHashMap<>();
        for (String tbl : selectedTables) {
            try {
                List<Map<String, Object>> cols = dbInstanceService.getTableColumns(instanceId, safeDb, tbl);
                schemaColumns.put(tbl, cols != null ? cols : Collections.emptyList());
            } catch (Exception e) {
                warnings.add("表 " + tbl + " 字段元数据读取受限，已尝试结构预览回退");
                schemaColumns.put(tbl, Collections.emptyList());
                try {
                    String ddl = dbInstanceService.getTableDdl(instanceId, safeDb, tbl);
                    if (StringUtils.hasText(ddl)) {
                        schemaDdls.put(tbl, ddl);
                    }
                } catch (Exception ignored) {
                }
            }
        }

        // 3. 加载实例生效脱敏规则用于提示约束及后置防侧信道校验
        List<DataMaskingRule> activeRules = (dataMaskingRuleService != null)
                ? dataMaskingRuleService.listActiveRulesForInstance(instanceId)
                : Collections.emptyList();
        List<String> sensitiveHints = extractSensitiveColumnHints(activeRules, selectedTables);

        String ddlOnlyContext = buildDdlOnlyPromptContext(dbType, safeDb, schemaColumns, schemaDdls, sensitiveHints);

        // 4. 路由至已配置 AI 大模型或本地确定性启发式降级引擎
        ProviderDetail provider = aiConfigService != null ? aiConfigService.getActiveProviderDetail() : null;
        String candidateSql;
        String explanation;
        String mode;

        if (isAiModelConfigured(provider)) {
            String endpoint = provider.getEndpoint().trim();
            if (outboundUrlValidator != null) {
                String ssrfErr = outboundUrlValidator.validateLlmEndpoint(endpoint, provider.getProviderId());
                if (ssrfErr != null) {
                    throw new BusinessException("A0403", "AI 接口端点安全策略拦截：" + ssrfErr);
                }
            }
            String systemPrompt = buildControlledSystemPrompt(dbType, ddlOnlyContext);
            String llmRaw = invokeLlmHttp(provider, systemPrompt, cleanPrompt);
            ParsedSqlResponse parsed = parseLlmSqlResponse(llmRaw);
            candidateSql = parsed.sql();
            explanation = parsed.explanation();
            mode = MODE_AI_MODEL;
        } else {
            warnings.add("当前未配置外部大模型密钥，已自动切换为本地确定性规则引擎生成只读查询语句");
            ParsedSqlResponse fallback = generateHeuristicFallbackSql(dbType, safeDb, schemaColumns, sensitiveHints, cleanPrompt);
            candidateSql = fallback.sql();
            explanation = fallback.explanation();
            mode = MODE_HEURISTIC_FALLBACK;
        }

        if (!StringUtils.hasText(candidateSql)) {
            throw new BusinessException("A0400", "未能生成有效的只读 SQL，请补充更明确的表名与查询条件");
        }
        String normalizedSql = normalizeGeneratedSql(candidateSql);

        // 5. 强制执行只读 SQL 校验 + 敏感脱敏列防侧信道校验（Fail-Closed）
        validateGeneratedReadOnlySql(normalizedSql, dbType, safeDb, activeRules);

        recordAuditSafe(user.getUsername(), "TEXT2SQL_GEN",
                String.format("inst=%d, db=%s, mode=%s, tables=%d",
                        instanceId, safeDb, mode, selectedTables.size()));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sql", normalizedSql);
        result.put("explanation", explanation);
        result.put("tablesUsed", new ArrayList<>(selectedTables));
        result.put("ddlOnlyEnforced", true);
        result.put("readOnlyVerified", true);
        result.put("maskingSideChannelPassed", true);
        result.put("mode", mode);
        result.put("warnings", warnings);
        return result;
    }

    /**
     * 静态纯方法：仅根据表与字段元数据构造 DDL-Only 提示上下文（绝不包含业务数据行）。
     */
    public static String buildDdlOnlyPromptContext(String dbType, String dbName,
                                                   Map<String, List<Map<String, Object>>> tableColumns,
                                                   Map<String, String> tableDdls,
                                                   List<String> sensitiveColumnHints) {
        StringBuilder sb = new StringBuilder();
        sb.append("-- SCHEMA_METADATA_ONLY (ZERO_BUSINESS_ROWS)\n");
        sb.append("-- Dialect: ").append(dbType != null ? dbType : "mysql")
                .append(" | Database: ").append(dbName != null ? dbName : "default").append("\n");
        if (tableColumns != null) {
            int count = 0;
            for (Map.Entry<String, List<Map<String, Object>>> entry : tableColumns.entrySet()) {
                if (count >= MAX_SCHEMA_TABLES) {
                    break;
                }
                String tbl = entry.getKey();
                List<Map<String, Object>> cols = entry.getValue();
                if (cols != null && !cols.isEmpty()) {
                    sb.append("CREATE TABLE ").append(tbl).append(" (\n");
                    int maxCols = Math.min(cols.size(), 40);
                    for (int i = 0; i < maxCols; i++) {
                        Map<String, Object> col = cols.get(i);
                        String colName = String.valueOf(col.getOrDefault("columnName", ""));
                        String colType = String.valueOf(col.getOrDefault("columnType", "VARCHAR"));
                        String comment = col.get("columnComment") != null ? String.valueOf(col.get("columnComment")).trim() : "";
                        sb.append("  ").append(colName).append(" ").append(colType);
                        if (!comment.isEmpty()) {
                            sb.append(" /* ").append(comment.replaceAll("[\\r\\n]+", " ")).append(" */");
                        }
                        sb.append(i + 1 < maxCols ? ",\n" : "\n");
                    }
                    sb.append(");\n");
                } else if (tableDdls != null && StringUtils.hasText(tableDdls.get(tbl))) {
                    sb.append(tableDdls.get(tbl)).append("\n");
                } else {
                    sb.append("-- Table ").append(tbl).append(" (no column metadata available)\n");
                }
                count++;
            }
        }
        if (sensitiveColumnHints != null && !sensitiveColumnHints.isEmpty()) {
            sb.append("-- Masked/Sensitive columns (NEVER use LIKE, range >, <, BETWEEN, ORDER BY, GROUP BY, or substring functions on these): ")
                    .append(String.join(", ", sensitiveColumnHints))
                    .append("\n");
        }
        return sb.toString();
    }

    /**
     * 对生成的 SQL 强制执行只读性与脱敏列防侧信道双重拦截。
     */
    public static void validateGeneratedReadOnlySql(String sql, String dbType, String dbName,
                                                    List<DataMaskingRule> activeRules) {
        SqlQueryService.validateReadOnlySql(sql, false, dbType);
        if (activeRules != null && !activeRules.isEmpty()) {
            List<SqlMaskingResolver.SideChannelViolation> violations =
                    SqlMaskingResolver.detectSensitiveSideChannelViolations(sql, dbType, dbName, activeRules);
            if (!violations.isEmpty()) {
                SqlMaskingResolver.SideChannelViolation first = violations.get(0);
                throw new BusinessException("A0403",
                        "安全拦截：生成的 SQL 触发脱敏敏感列侧信道风险（列 [" + first.column() + "] / "
                                + first.clause() + " - " + first.reason() + "），已自动阻断返回");
            }
        }
    }

    /**
     * 可在单测中覆写的远端大模型 HTTP 调用入口（无重定向 + SSRF 已前置校验）。
     */
    protected String invokeLlmHttp(ProviderDetail provider, String systemPrompt, String userPrompt) {
        String endpoint = provider.getEndpoint().trim();
        String model = StringUtils.hasText(provider.getModel()) ? provider.getModel().trim() : "deepseek-chat";
        String apiKey = provider.getApiKey() != null ? provider.getApiKey().trim() : "";

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (!apiKey.isEmpty()) {
            headers.setBearerAuth(apiKey);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)
        ));
        body.put("temperature", provider.getTemperature() != null ? Math.min(provider.getTemperature(), 0.3) : 0.1);
        body.put("max_tokens", provider.getMaxTokens() != null ? Math.min(provider.getMaxTokens(), 2048) : 1024);

        try {
            ResponseEntity<String> response = sharedRestTemplate.postForEntity(
                    endpoint, new HttpEntity<>(body, headers), String.class);
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new BusinessException("A0500", "智能模型服务返回异常状态码 (HTTP " + response.getStatusCode().value() + ")");
            }
            JsonNode root = objectMapper.readTree(response.getBody());
            JsonNode choices = root.path("choices");
            if (choices.isArray() && !choices.isEmpty()) {
                return choices.get(0).path("message").path("content").asText("");
            }
            throw new BusinessException("A0500", "智能模型未返回有效文本结果");
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("[TextToSql] LLM HTTP invocation failed: {}", e.getMessage());
            throw new BusinessException("A0500", "调用智能模型接口失败，请检查模型配置与网络连通性");
        }
    }

    private List<String> resolveTargetTables(Long instanceId, String safeDb,
                                             List<String> requestedTables, List<String> warnings) {
        Set<String> resolved = new LinkedHashSet<>();
        if (requestedTables != null && !requestedTables.isEmpty()) {
            for (String raw : requestedTables) {
                if (raw == null || raw.isBlank()) continue;
                resolved.add(JdbcUrlSecurityValidator.validateDbName(raw.trim()));
                if (resolved.size() >= MAX_SCHEMA_TABLES) {
                    if (requestedTables.size() > MAX_SCHEMA_TABLES) {
                        warnings.add("选定表数量超过单次上限，已自动截取前 " + MAX_SCHEMA_TABLES + " 张表用于生成上下文");
                    }
                    break;
                }
            }
        }
        if (resolved.isEmpty()) {
            try {
                List<Map<String, Object>> tables = dbInstanceService.listTables(instanceId, safeDb);
                if (tables != null) {
                    for (Map<String, Object> t : tables) {
                        Object tn = t.get("tableName");
                        if (tn != null && !String.valueOf(tn).isBlank()) {
                            resolved.add(JdbcUrlSecurityValidator.validateDbName(String.valueOf(tn).trim()));
                            if (resolved.size() >= MAX_SCHEMA_TABLES) {
                                break;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                warnings.add("自动探测数据库表列表失败：" + e.getMessage());
            }
        }
        if (resolved.isEmpty()) {
            throw new BusinessException("A0400", "请至少选择一张有效数据表以构建表结构上下文");
        }
        return new ArrayList<>(resolved);
    }

    private boolean isAiModelConfigured(ProviderDetail provider) {
        if (provider == null || !StringUtils.hasText(provider.getEndpoint())) {
            return false;
        }
        if ("ollama".equalsIgnoreCase(provider.getProviderId())) {
            return true;
        }
        String key = provider.getApiKey() != null ? provider.getApiKey().trim() : "";
        return !key.isEmpty() && !"mock-api-key".equalsIgnoreCase(key);
    }

    private static String buildControlledSystemPrompt(String dbType, String ddlOnlyContext) {
        return "你是一名严格遵守企业数据安全规范的数据库只读查询专家。\n"
                + "请仅依据下方提供的 " + dbType + " 表结构 DDL 元数据，将用户自然语言需求转换为单条安全、可执行的只读 SELECT SQL。\n"
                + "强制安全红线：\n"
                + "1. 严禁生成 INSERT、UPDATE、DELETE、DROP、ALTER、TRUNCATE、CREATE、CALL、INTO OUTFILE、FOR UPDATE 或多条分号拼接语句；\n"
                + "2. 严禁对脱敏敏感列使用 LIKE/REGEXP/BETWEEN/>/</ORDER BY/GROUP BY 或字符串拆解函数；\n"
                + "3. 严禁杜撰不存在的表名或字段名，默认补充合理的 LIMIT 限制返回行数；\n"
                + "4. 仅以 JSON 格式返回：{\"sql\": \"SELECT ...\", \"explanation\": \"简要中文说明\"}。\n\n"
                + ddlOnlyContext;
    }

    private ParsedSqlResponse parseLlmSqlResponse(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ParsedSqlResponse("", "模型未返回有效内容");
        }
        String trimmed = stripCodeFence(raw.trim());
        try {
            JsonNode node = objectMapper.readTree(trimmed);
            if (node.isObject() && node.has("sql")) {
                String sql = node.path("sql").asText("").trim();
                String exp = node.path("explanation").asText("已基于授权表结构生成只读查询语句").trim();
                return new ParsedSqlResponse(sql, exp);
            }
        } catch (Exception ignored) {
        }
        // 回退提取裸 SQL
        return new ParsedSqlResponse(trimmed, "已基于授权表结构生成只读查询语句");
    }

    private static ParsedSqlResponse generateHeuristicFallbackSql(String dbType,
                                                                  String dbName,
                                                                  Map<String, List<Map<String, Object>>> schemaColumns,
                                                                  List<String> sensitiveHints,
                                                                  String prompt) {
        String lowerPrompt = prompt.toLowerCase(Locale.ROOT);
        String primaryTable = schemaColumns.keySet().iterator().next();
        for (String tbl : schemaColumns.keySet()) {
            if (lowerPrompt.contains(tbl.toLowerCase(Locale.ROOT))) {
                primaryTable = tbl;
                break;
            }
        }

        List<Map<String, Object>> cols = schemaColumns.getOrDefault(primaryTable, Collections.emptyList());
        Set<String> sensitiveLower = new LinkedHashSet<>();
        for (String h : sensitiveHints) {
            String clean = h.toLowerCase(Locale.ROOT);
            int dot = clean.lastIndexOf('.');
            sensitiveLower.add(dot >= 0 ? clean.substring(dot + 1) : clean);
        }

        int limitVal = 100;
        Matcher lm = LIMIT_HINT_PATTERN.matcher(prompt);
        if (lm.find()) {
            try {
                limitVal = Math.max(1, Math.min(Integer.parseInt(lm.group(1)), 1000));
            } catch (NumberFormatException ignored) {
            }
        }

        if (COUNT_INTENT_PATTERN.matcher(prompt).find()) {
            String sql = "SELECT COUNT(*) AS total_count FROM " + primaryTable;
            return new ParsedSqlResponse(sql,
                    "本地规则引擎根据统计意图生成针对表 [" + primaryTable + "] 的只读计数查询（库：" + dbName + "）");
        }

        List<String> selectedCols = new ArrayList<>();
        String orderCol = null;
        for (Map<String, Object> c : cols) {
            String colName = c.get("columnName") != null ? String.valueOf(c.get("columnName")).trim() : "";
            if (colName.isEmpty()) continue;
            if (selectedCols.size() < 12) {
                selectedCols.add(colName);
            }
            String lowerCol = colName.toLowerCase(Locale.ROOT);
            if (!sensitiveLower.contains(lowerCol) && orderCol == null
                    && (lowerCol.equals("created_at") || lowerCol.equals("create_time")
                    || lowerCol.equals("updated_at") || lowerCol.equals("id"))) {
                orderCol = colName;
            }
        }

        String projection = selectedCols.isEmpty() ? "*" : String.join(", ", selectedCols);
        StringBuilder sql = new StringBuilder();
        if ("sqlserver".equalsIgnoreCase(dbType)) {
            sql.append("SELECT TOP ").append(limitVal).append(" ").append(projection).append(" FROM ").append(primaryTable);
            if (RECENT_INTENT_PATTERN.matcher(prompt).find() && orderCol != null) {
                sql.append(" ORDER BY ").append(orderCol).append(" DESC");
            }
        } else if ("oracle".equalsIgnoreCase(dbType)) {
            sql.append("SELECT ").append(projection).append(" FROM ").append(primaryTable);
            if (RECENT_INTENT_PATTERN.matcher(prompt).find() && orderCol != null) {
                sql.append(" ORDER BY ").append(orderCol).append(" DESC");
            }
            sql.append(" FETCH FIRST ").append(limitVal).append(" ROWS ONLY");
        } else {
            sql.append("SELECT ").append(projection).append(" FROM ").append(primaryTable);
            if (RECENT_INTENT_PATTERN.matcher(prompt).find() && orderCol != null) {
                sql.append(" ORDER BY ").append(orderCol).append(" DESC");
            }
            sql.append(" LIMIT ").append(limitVal);
        }

        return new ParsedSqlResponse(sql.toString(),
                "本地规则引擎已根据表 [" + primaryTable + "] 的结构元数据生成只读预览查询，请按需补充筛选条件");
    }

    private static List<String> extractSensitiveColumnHints(List<DataMaskingRule> activeRules, List<String> tables) {
        if (activeRules == null || activeRules.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> tableSet = new LinkedHashSet<>();
        for (String t : tables) {
            tableSet.add(t.toLowerCase(Locale.ROOT));
        }
        Set<String> hints = new LinkedHashSet<>();
        for (DataMaskingRule rule : activeRules) {
            if (rule == null || !StringUtils.hasText(rule.getColumnName())) continue;
            String tbl = rule.getTableName() != null ? rule.getTableName().trim() : "";
            if (tbl.isEmpty() || "*".equals(tbl) || tableSet.contains(tbl.toLowerCase(Locale.ROOT))) {
                hints.add((tbl.isEmpty() ? "*" : tbl) + "." + rule.getColumnName().trim());
            }
        }
        return new ArrayList<>(hints);
    }

    private static String stripCodeFence(String text) {
        String s = text;
        if (s.startsWith("```json")) {
            s = s.substring(7);
        } else if (s.startsWith("```sql")) {
            s = s.substring(6);
        } else if (s.startsWith("```")) {
            s = s.substring(3);
        }
        if (s.endsWith("```")) {
            s = s.substring(0, s.length() - 3);
        }
        return s.trim();
    }

    private static String normalizeGeneratedSql(String sql) {
        String s = stripCodeFence(sql).trim();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            String safeOp = operator != null && operator.length() > 100 ? operator.substring(0, 100) : operator;
            auditChainService.appendAuditLog(0L, safeOp, "-- [TEXT_TO_SQL] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("[TextToSql] Append audit log skipped: {}", e.getMessage());
        }
    }

    private record ParsedSqlResponse(String sql, String explanation) {
    }
}
