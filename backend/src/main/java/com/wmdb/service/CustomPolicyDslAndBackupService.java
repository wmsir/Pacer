package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLBooleanExpr;
import com.alibaba.druid.sql.ast.expr.SQLInListExpr;
import com.alibaba.druid.sql.ast.expr.SQLInSubQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntegerExpr;
import com.alibaba.druid.sql.ast.statement.*;
import com.alibaba.druid.sql.dialect.mysql.ast.MySqlKey;
import com.alibaba.druid.sql.dialect.mysql.ast.MySqlPrimaryKey;
import com.alibaba.druid.sql.dialect.mysql.ast.MySqlUnique;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlAlterTableChangeColumn;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlAlterTableModifyColumn;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlDeleteStatement;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.rollback.DmlBackupService;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.utils.SqlSplitUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * V18 Policy-as-Code 自定义 SQL 审核规则 DSL 引擎、可视化沙盒测试与 Fail-Closed 变更前镜像回滚快照服务
 * <p>
 * 1. 支持 7 类声明式 DSL 规则（{@code TABLE_REQUIRED_COLUMNS}、{@code MAX_INDEX_COUNT}、
 *    {@code MAX_VARCHAR_LEN}、{@code MAX_IN_ITEMS}、{@code NAMING_REGEX}、
 *    {@code FORBIDDEN_AST_CLAUSE}、{@code REQUIRE_COMMENT}）与正/反例沙盒矩阵验证；
 * 2. 支持变更前镜像回滚快照采集、SHA-256 完整性防篡改校验与一键生成预填充逆向回滚工单。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CustomPolicyDslAndBackupService {

    public static final Set<String> SUPPORTED_DSL_KINDS = Set.of(
            "TABLE_REQUIRED_COLUMNS",
            "MAX_INDEX_COUNT",
            "MAX_VARCHAR_LEN",
            "MAX_IN_ITEMS",
            "NAMING_REGEX",
            "FORBIDDEN_AST_CLAUSE",
            "REQUIRE_COMMENT"
    );

    private static final Set<String> ALLOWED_CATEGORIES = Set.of("DDL", "DML", "DQL", "SECURITY", "PERFORMANCE");
    private static final Set<String> ALLOWED_SEVERITIES = Set.of("BLOCK", "WARN", "INFO");
    private static final Set<String> ALLOWED_ENV_SCOPES = Set.of("ALL", "PROD", "TEST", "DEV");

    private static final Pattern PAT_VARCHAR = Pattern.compile("(?i)\\b(?:N?VARCHAR2?|CHARACTER\\s+VARYING)\\s*\\(\\s*(\\d+)\\s*\\)");
    private static final Pattern PAT_LEADING_LIKE = Pattern.compile("(?i)\\bLIKE\\s+'%");
    private static final Pattern PAT_ORDER_BY_RAND = Pattern.compile("(?i)\\bORDER\\s+BY\\s+RAND(?:OM)?\\s*\\(");
    private static final Pattern PAT_OUTFILE_LOAD = Pattern.compile("(?i)\\bINTO\\s+(?:OUTFILE|DUMPFILE)\\b|\\bLOAD\\s+DATA\\b");
    private static final Pattern PAT_GRANT_REVOKE = Pattern.compile("(?i)^\\s*(?:GRANT|REVOKE|CREATE\\s+USER|ALTER\\s+USER|DROP\\s+USER)\\b");
    private static final Pattern PAT_BACKUP_ROWS_COMMENT = Pattern.compile("改动前共\\s*(\\d+)\\s*行");
    private static final Pattern PAT_PG_COMMENT_TABLE = Pattern.compile("(?i)COMMENT\\s+ON\\s+TABLE\\s+([`\"\\w.]+)\\s+IS\\s+'([^']+)'");
    private static final Pattern PAT_PG_COMMENT_COL = Pattern.compile("(?i)COMMENT\\s+ON\\s+COLUMN\\s+([`\"\\w.]+)\\.([`\"\\w]+)\\s+IS\\s+'([^']+)'");
    private static final DateTimeFormatter CREATE_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final CustomPolicyDslRuleMapper dslRuleMapper;
    private final TicketRollbackSnapshotMapper rollbackSnapshotMapper;
    private final SqlTicketMapper sqlTicketMapper;
    private final SqlTicketDetailMapper sqlTicketDetailMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final DmlBackupService dmlBackupService;
    private final PrivilegeGuard privilegeGuard;
    private final ObjectMapper objectMapper;

    private Clock clock = Clock.systemUTC();

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    // =========================================================================
    // 1. Policy-as-Code 自定义 SQL 审核规则 DSL CRUD 与执行引擎
    // =========================================================================

    public List<Map<String, Object>> listDslRules(SysUser user) {
        requireUser(user);
        String tenantId = resolveTenant(user);
        List<CustomPolicyDslRule> rules = safeList(dslRuleMapper.selectList(
                new QueryWrapper<CustomPolicyDslRule>()
                        .eq("tenant_id", tenantId)
                        .orderByDesc("id")));
        List<Map<String, Object>> out = new ArrayList<>(rules.size());
        for (CustomPolicyDslRule r : rules) {
            out.add(toRuleView(r));
        }
        return out;
    }

    public Map<String, Object> saveDslRule(SysUser user, Map<String, Object> req) {
        requireUser(user);
        requirePolicyAdminRole(user);
        Map<String, Object> input = req != null ? req : Collections.emptyMap();
        String tenantId = resolveTenant(user);

        Long id = parseLong(input.get("id"));
        CustomPolicyDslRule existing = null;
        if (id != null) {
            existing = dslRuleMapper.selectOne(new QueryWrapper<CustomPolicyDslRule>()
                    .eq("id", id).eq("tenant_id", tenantId).last("LIMIT 1"));
            if (existing == null) {
                throw new BusinessException("A0404", "自定义策略规则不存在或无权编辑");
            }
        }

        String ruleCode = str(input.get("ruleCode"));
        if (ruleCode.isEmpty() && existing != null) {
            ruleCode = existing.getRuleCode();
        }
        if (ruleCode.isEmpty() || !ruleCode.matches("^[A-Za-z0-9_.-]{2,64}$")) {
            throw new BusinessException("A0400", "规则编码格式非法（仅支持 2~64 位字母、数字、下划线、点或连字符）");
        }

        String title = str(input.get("title"));
        if (title.isEmpty() && existing != null) title = existing.getTitle();
        if (title.isEmpty()) {
            throw new BusinessException("A0400", "规则标题不能为空");
        }
        if (title.length() > 160) {
            title = title.substring(0, 160);
        }

        String dslKind = str(input.get("dslKind")).toUpperCase(Locale.ROOT);
        if (dslKind.isEmpty() && existing != null) dslKind = existing.getDslKind();
        if (!SUPPORTED_DSL_KINDS.contains(dslKind)) {
            throw new BusinessException("A0400", "不支持的声明式规则类型 dslKind：" + dslKind);
        }

        String category = str(input.get("category")).toUpperCase(Locale.ROOT);
        if (category.isEmpty()) category = existing != null ? existing.getCategory() : "DDL";
        if (!ALLOWED_CATEGORIES.contains(category)) {
            throw new BusinessException("A0400", "不支持的规则分类：" + category);
        }

        String severity = str(input.get("severity")).toUpperCase(Locale.ROOT);
        if (severity.isEmpty()) severity = existing != null ? existing.getSeverity() : "WARN";
        if (!ALLOWED_SEVERITIES.contains(severity)) {
            throw new BusinessException("A0400", "不支持的告警级别：" + severity + "（仅允许 BLOCK / WARN / INFO）");
        }

        String envScope = str(input.get("envScope")).toUpperCase(Locale.ROOT);
        if (envScope.isEmpty()) envScope = existing != null ? existing.getEnvScope() : "ALL";
        if (!ALLOWED_ENV_SCOPES.contains(envScope)) {
            throw new BusinessException("A0400", "不支持的环境作用域：" + envScope + "（仅允许 ALL / PROD / TEST / DEV）");
        }

        Map<String, Object> configMap = parseConfigMap(input.get("dslConfig") != null
                ? input.get("dslConfig") : input.get("dslConfigJson"));
        if (configMap.isEmpty() && existing != null && existing.getDslConfigJson() != null) {
            configMap = parseConfigMap(existing.getDslConfigJson());
        }
        validateDslConfig(dslKind, configMap);

        List<String> posSamples = input.containsKey("positiveSamples") || input.containsKey("positiveSamplesJson")
                ? parseStringList(input.get("positiveSamples") != null
                ? input.get("positiveSamples") : input.get("positiveSamplesJson"))
                : (existing != null ? parseStringList(existing.getPositiveSamplesJson()) : Collections.emptyList());

        List<String> negSamples = input.containsKey("negativeSamples") || input.containsKey("negativeSamplesJson")
                ? parseStringList(input.get("negativeSamples") != null
                ? input.get("negativeSamples") : input.get("negativeSamplesJson"))
                : (existing != null ? parseStringList(existing.getNegativeSamplesJson()) : Collections.emptyList());

        int enabled = existing != null && existing.getEnabled() != null ? existing.getEnabled() : 1;
        if (input.containsKey("enabled")) {
            enabled = toIntFlag(input.get("enabled"), 1);
        }

        Date now = Date.from(clock.instant());
        CustomPolicyDslRule rule = CustomPolicyDslRule.builder()
                .id(existing != null ? existing.getId() : null)
                .tenantId(tenantId)
                .ruleCode(ruleCode)
                .title(title)
                .category(category)
                .severity(severity)
                .envScope(envScope)
                .dslKind(dslKind)
                .dslConfigJson(toJsonQuietly(configMap, "{}"))
                .positiveSamplesJson(toJsonQuietly(posSamples, "[]"))
                .negativeSamplesJson(toJsonQuietly(negSamples, "[]"))
                .enabled(enabled)
                .lastTestPassed(existing != null ? existing.getLastTestPassed() : null)
                .createdBy(existing != null ? existing.getCreatedBy() : user.getUsername())
                .createdAt(existing != null ? existing.getCreatedAt() : now)
                .updatedAt(now)
                .build();

        if (existing == null) {
            dslRuleMapper.insert(rule);
        } else {
            dslRuleMapper.updateById(rule);
        }
        return toRuleView(rule);
    }

    public Map<String, Object> deleteDslRule(SysUser user, Long id) {
        requireUser(user);
        requirePolicyAdminRole(user);
        if (id == null) {
            throw new BusinessException("A0400", "必须指定待删除的规则 ID");
        }
        String tenantId = resolveTenant(user);
        CustomPolicyDslRule existing = dslRuleMapper.selectOne(new QueryWrapper<CustomPolicyDslRule>()
                .eq("id", id).eq("tenant_id", tenantId).last("LIMIT 1"));
        if (existing == null) {
            throw new BusinessException("A0404", "自定义策略规则不存在或无权删除");
        }
        dslRuleMapper.deleteById(existing.getId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true);
        out.put("id", existing.getId());
        out.put("ruleCode", existing.getRuleCode());
        return out;
    }

    public Map<String, Object> evaluateSqlAgainstDslRules(SysUser user, String sql, String env, List<Long> ruleIds) {
        requireUser(user);
        String tenantId = resolveTenant(user);
        String normalizedEnv = (env != null && !env.isBlank()) ? env.trim().toUpperCase(Locale.ROOT) : "ALL";

        QueryWrapper<CustomPolicyDslRule> qw = new QueryWrapper<CustomPolicyDslRule>()
                .eq("tenant_id", tenantId)
                .eq("enabled", 1);
        if (ruleIds != null && !ruleIds.isEmpty()) {
            qw.in("id", ruleIds);
        }
        qw.orderByAsc("id");
        List<CustomPolicyDslRule> candidates = safeList(dslRuleMapper.selectList(qw));
        List<CustomPolicyDslRule> activeRules = new ArrayList<>();
        for (CustomPolicyDslRule r : candidates) {
            if (r == null) continue;
            String scope = r.getEnvScope() != null ? r.getEnvScope().trim().toUpperCase(Locale.ROOT) : "ALL";
            if ("ALL".equals(scope) || "ALL".equals(normalizedEnv) || scope.equals(normalizedEnv)) {
                activeRules.add(r);
            }
        }
        return evaluateSqlWithRuleList(sql, activeRules);
    }

    public Map<String, Object> runDslRuleSandboxTest(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Map<String, Object> input = req != null ? req : Collections.emptyMap();
        String tenantId = resolveTenant(user);

        Long ruleId = parseLong(input.get("ruleId") != null ? input.get("ruleId") : input.get("id"));
        CustomPolicyDslRule persistedRule = null;
        if (ruleId != null) {
            persistedRule = dslRuleMapper.selectOne(new QueryWrapper<CustomPolicyDslRule>()
                    .eq("id", ruleId).eq("tenant_id", tenantId).last("LIMIT 1"));
            if (persistedRule == null) {
                throw new BusinessException("A0404", "指定的自定义策略规则不存在");
            }
        }

        String dslKind = str(input.get("dslKind")).toUpperCase(Locale.ROOT);
        if (dslKind.isEmpty() && persistedRule != null) dslKind = persistedRule.getDslKind();
        if (!SUPPORTED_DSL_KINDS.contains(dslKind)) {
            throw new BusinessException("A0400", "沙盒测试必须指定合法的 dslKind");
        }

        Map<String, Object> configMap = parseConfigMap(input.get("dslConfig") != null
                ? input.get("dslConfig") : input.get("dslConfigJson"));
        if (configMap.isEmpty() && persistedRule != null) {
            configMap = parseConfigMap(persistedRule.getDslConfigJson());
        }
        validateDslConfig(dslKind, configMap);

        List<String> positiveSamples = (input.containsKey("positiveSamples") || input.containsKey("positiveSamplesJson"))
                ? parseStringList(input.get("positiveSamples") != null
                ? input.get("positiveSamples") : input.get("positiveSamplesJson"))
                : (persistedRule != null ? parseStringList(persistedRule.getPositiveSamplesJson()) : Collections.emptyList());

        List<String> negativeSamples = (input.containsKey("negativeSamples") || input.containsKey("negativeSamplesJson"))
                ? parseStringList(input.get("negativeSamples") != null
                ? input.get("negativeSamples") : input.get("negativeSamplesJson"))
                : (persistedRule != null ? parseStringList(persistedRule.getNegativeSamplesJson()) : Collections.emptyList());

        if (positiveSamples.isEmpty() && negativeSamples.isEmpty()) {
            throw new BusinessException("A0400", "沙盒测试至少需要提供 1 条正例（positiveSamples）或反例（negativeSamples）SQL");
        }

        CustomPolicyDslRule evalRule = CustomPolicyDslRule.builder()
                .id(persistedRule != null ? persistedRule.getId() : 0L)
                .ruleCode(!str(input.get("ruleCode")).isEmpty() ? str(input.get("ruleCode"))
                        : (persistedRule != null ? persistedRule.getRuleCode() : "SANDBOX_RULE"))
                .title(!str(input.get("title")).isEmpty() ? str(input.get("title"))
                        : (persistedRule != null ? persistedRule.getTitle() : "沙盒规则预演"))
                .category(!str(input.get("category")).isEmpty() ? str(input.get("category")).toUpperCase(Locale.ROOT)
                        : (persistedRule != null ? persistedRule.getCategory() : "DDL"))
                .severity(!str(input.get("severity")).isEmpty() ? str(input.get("severity")).toUpperCase(Locale.ROOT)
                        : (persistedRule != null ? persistedRule.getSeverity() : "BLOCK"))
                .dslKind(dslKind)
                .dslConfigJson(toJsonQuietly(configMap, "{}"))
                .enabled(1)
                .build();

        List<Map<String, Object>> positiveResults = new ArrayList<>();
        List<Map<String, Object>> negativeResults = new ArrayList<>();
        int passedSamples = 0;
        int failedSamples = 0;

        for (int i = 0; i < positiveSamples.size(); i++) {
            String sampleSql = positiveSamples.get(i);
            Map<String, Object> eval = evaluateSqlWithRuleList(sampleSql, List.of(evalRule));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> violations = (List<Map<String, Object>>) eval.get("violations");
            boolean triggered = violations != null && !violations.isEmpty();
            boolean samplePassed = !triggered;
            if (samplePassed) passedSamples++; else failedSamples++;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", i + 1);
            row.put("sampleType", "POSITIVE");
            row.put("sql", sampleSql);
            row.put("expected", "PASS");
            row.put("actualTriggered", triggered);
            row.put("passed", samplePassed);
            row.put("violations", violations);
            positiveResults.add(row);
        }

        for (int i = 0; i < negativeSamples.size(); i++) {
            String sampleSql = negativeSamples.get(i);
            Map<String, Object> eval = evaluateSqlWithRuleList(sampleSql, List.of(evalRule));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> violations = (List<Map<String, Object>>) eval.get("violations");
            boolean triggered = violations != null && !violations.isEmpty();
            boolean samplePassed = triggered;
            if (samplePassed) passedSamples++; else failedSamples++;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", i + 1);
            row.put("sampleType", "NEGATIVE");
            row.put("sql", sampleSql);
            row.put("expected", "TRIGGER");
            row.put("actualTriggered", triggered);
            row.put("passed", samplePassed);
            row.put("violations", violations);
            negativeResults.add(row);
        }

        boolean allPassed = failedSamples == 0 && (passedSamples > 0);
        if (persistedRule != null) {
            persistedRule.setLastTestPassed(allPassed ? 1 : 0);
            persistedRule.setUpdatedAt(Date.from(clock.instant()));
            dslRuleMapper.updateById(persistedRule);
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ruleId", persistedRule != null ? persistedRule.getId() : null);
        report.put("ruleCode", evalRule.getRuleCode());
        report.put("dslKind", dslKind);
        report.put("allPassed", allPassed);
        report.put("lastTestPassed", allPassed ? 1 : 0);
        report.put("totalSamples", positiveSamples.size() + negativeSamples.size());
        report.put("passedSamples", passedSamples);
        report.put("failedSamples", failedSamples);
        report.put("positiveResults", positiveResults);
        report.put("negativeResults", negativeResults);
        return report;
    }

    /**
     * 纯函数式评估入口：对输入 SQL 逐条语句执行已选全部声明式 DSL 规则。
     */
    public Map<String, Object> evaluateSqlWithRuleList(String sql, List<CustomPolicyDslRule> rules) {
        List<CustomPolicyDslRule> activeRules = rules != null ? rules : Collections.emptyList();
        if (sql == null || sql.isBlank()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("passed", true);
            empty.put("evaluatedRuleCount", activeRules.size());
            empty.put("statementCount", 0);
            empty.put("blockCount", 0);
            empty.put("warnCount", 0);
            empty.put("infoCount", 0);
            empty.put("violations", Collections.emptyList());
            return empty;
        }

        ParsedBatch parsed = parseSqlStatementsBestEffort(sql);
        List<Map<String, Object>> violations = new ArrayList<>();

        // 统计跨语句补充上下文（如 PG COMMENT ON / 后续 CREATE INDEX / ALTER TABLE ADD INDEX）
        Map<String, Integer> extraIndexesByTable = new HashMap<>();
        Set<String> commentedTables = new HashSet<>();
        Map<String, Set<String>> commentedColsByTable = new HashMap<>();
        collectCrossStatementMetadata(sql, parsed.statements, extraIndexesByTable, commentedTables, commentedColsByTable);

        for (CustomPolicyDslRule rule : activeRules) {
            if (rule == null || (rule.getEnabled() != null && rule.getEnabled() == 0)) continue;
            Map<String, Object> cfg = parseConfigMap(rule.getDslConfigJson());
            String kind = rule.getDslKind() != null ? rule.getDslKind().trim().toUpperCase(Locale.ROOT) : "";

            if (!parsed.statements.isEmpty()) {
                for (int i = 0; i < parsed.statements.size(); i++) {
                    SQLStatement stmt = parsed.statements.get(i);
                    String stmtSql = SQLUtils.toSQLString(stmt, parsed.dbType).trim();
                    evaluateRuleOnStatement(rule, kind, cfg, stmt, stmtSql, i + 1,
                            extraIndexesByTable, commentedTables, commentedColsByTable, violations);
                }
            } else {
                // 极少数特殊方言无法完成 AST 解析时走词法兜底评估
                evaluateRuleLexicalFallback(rule, kind, cfg, sql, 1, violations);
            }
        }

        int blockCount = 0;
        int warnCount = 0;
        int infoCount = 0;
        for (Map<String, Object> v : violations) {
            String sev = str(v.get("severity")).toUpperCase(Locale.ROOT);
            if ("BLOCK".equals(sev)) blockCount++;
            else if ("WARN".equals(sev)) warnCount++;
            else infoCount++;
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("passed", blockCount == 0);
        result.put("evaluatedRuleCount", activeRules.size());
        result.put("statementCount", Math.max(parsed.statements.size(), 1));
        result.put("blockCount", blockCount);
        result.put("warnCount", warnCount);
        result.put("infoCount", infoCount);
        result.put("violations", violations);
        return result;
    }

    private void evaluateRuleOnStatement(CustomPolicyDslRule rule,
                                         String kind,
                                         Map<String, Object> cfg,
                                         SQLStatement stmt,
                                         String stmtSql,
                                         int stmtIndex,
                                         Map<String, Integer> extraIndexesByTable,
                                         Set<String> commentedTables,
                                         Map<String, Set<String>> commentedColsByTable,
                                         List<Map<String, Object>> out) {
        switch (kind) {
            case "TABLE_REQUIRED_COLUMNS" -> checkTableRequiredColumns(rule, cfg, stmt, stmtSql, stmtIndex, out);
            case "MAX_INDEX_COUNT" -> checkMaxIndexCount(rule, cfg, stmt, stmtSql, stmtIndex, extraIndexesByTable, out);
            case "MAX_VARCHAR_LEN" -> checkMaxVarcharLen(rule, cfg, stmt, stmtSql, stmtIndex, out);
            case "MAX_IN_ITEMS" -> checkMaxInItems(rule, cfg, stmt, stmtSql, stmtIndex, out);
            case "NAMING_REGEX" -> checkNamingRegex(rule, cfg, stmt, stmtSql, stmtIndex, out);
            case "FORBIDDEN_AST_CLAUSE" -> checkForbiddenAstClause(rule, cfg, stmt, stmtSql, stmtIndex, out);
            case "REQUIRE_COMMENT" -> checkRequireComment(rule, cfg, stmt, stmtSql, stmtIndex, commentedTables, commentedColsByTable, out);
            default -> {
            }
        }
    }

    private void checkTableRequiredColumns(CustomPolicyDslRule rule, Map<String, Object> cfg,
                                           SQLStatement stmt, String stmtSql, int stmtIndex,
                                           List<Map<String, Object>> out) {
        if (!(stmt instanceof SQLCreateTableStatement ct)) return;
        List<String> required = extractStringListFromConfig(cfg, "requiredColumns", "columns");
        if (required.isEmpty()) return;
        boolean matchCase = Boolean.TRUE.equals(cfg.get("matchCase"));

        Set<String> actualCols = new HashSet<>();
        if (ct.getTableElementList() != null) {
            for (SQLTableElement el : ct.getTableElementList()) {
                if (el instanceof SQLColumnDefinition col) {
                    String colName = stripQuotes(col.getColumnName());
                    if (!colName.isEmpty()) {
                        actualCols.add(matchCase ? colName : colName.toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        List<String> missing = new ArrayList<>();
        for (String reqCol : required) {
            String probe = matchCase ? reqCol : reqCol.toLowerCase(Locale.ROOT);
            if (!actualCols.contains(probe)) {
                missing.add(reqCol);
            }
        }
        if (!missing.isEmpty()) {
            String table = stripQuotes(ct.getTableName());
            addViolation(out, rule, stmtIndex, stmtSql,
                    "建表 `" + table + "` 缺少企业规范必需字段：" + String.join("、", missing),
                    "请在 CREATE TABLE 中补齐字段：" + String.join(", ", missing));
        }
    }

    private void checkMaxIndexCount(CustomPolicyDslRule rule, Map<String, Object> cfg,
                                    SQLStatement stmt, String stmtSql, int stmtIndex,
                                    Map<String, Integer> extraIndexesByTable,
                                    List<Map<String, Object>> out) {
        int maxIndexes = extractIntConfig(cfg, 5, "maxIndexes", "max", "limit");
        boolean includePk = Boolean.TRUE.equals(cfg.get("includePrimaryKey"));
        boolean includeUnique = !cfg.containsKey("includeUnique") || Boolean.TRUE.equals(cfg.get("includeUnique"));

        if (stmt instanceof SQLCreateTableStatement ct) {
            int count = 0;
            if (ct.getTableElementList() != null) {
                for (SQLTableElement el : ct.getTableElementList()) {
                    if (el instanceof SQLPrimaryKey || el instanceof MySqlPrimaryKey) {
                        if (includePk) count++;
                    } else if (el instanceof MySqlUnique || el instanceof SQLUnique) {
                        if (includeUnique) count++;
                    } else if (el instanceof MySqlKey) {
                        count++;
                    } else if (el instanceof SQLColumnDefinition col && includePk) {
                        for (SQLColumnConstraint c : col.getConstraints()) {
                            if (c instanceof SQLColumnPrimaryKey) {
                                count++;
                                break;
                            }
                        }
                    }
                }
            }
            String table = stripQuotes(ct.getTableName()).toLowerCase(Locale.ROOT);
            int total = count + extraIndexesByTable.getOrDefault(table, 0);
            if (total > maxIndexes) {
                addViolation(out, rule, stmtIndex, stmtSql,
                        "表 `" + stripQuotes(ct.getTableName()) + "` 声明索引数量为 " + total + "，超过规则上限 " + maxIndexes,
                        "建议合并最左前缀冗余索引，控制单表索引数量不超过 " + maxIndexes + " 个");
            }
        }
    }

    private void checkMaxVarcharLen(CustomPolicyDslRule rule, Map<String, Object> cfg,
                                    SQLStatement stmt, String stmtSql, int stmtIndex,
                                    List<Map<String, Object>> out) {
        int maxLen = extractIntConfig(cfg, 512, "maxLength", "maxLen", "max");
        List<String> offending = new ArrayList<>();

        if (stmt instanceof SQLCreateTableStatement ct && ct.getTableElementList() != null) {
            for (SQLTableElement el : ct.getTableElementList()) {
                if (el instanceof SQLColumnDefinition col && col.getDataType() != null) {
                    inspectVarcharColumn(stripQuotes(col.getColumnName()), col.getDataType().toString(), maxLen, offending);
                }
            }
        } else if (stmt instanceof SQLAlterTableStatement alt && alt.getItems() != null) {
            for (SQLAlterTableItem item : alt.getItems()) {
                if (item instanceof SQLAlterTableAddColumn addCol && addCol.getColumns() != null) {
                    for (SQLColumnDefinition col : addCol.getColumns()) {
                        if (col.getDataType() != null) {
                            inspectVarcharColumn(stripQuotes(col.getColumnName()), col.getDataType().toString(), maxLen, offending);
                        }
                    }
                } else if (item instanceof MySqlAlterTableModifyColumn modCol && modCol.getNewColumnDefinition() != null) {
                    SQLColumnDefinition col = modCol.getNewColumnDefinition();
                    if (col.getDataType() != null) {
                        inspectVarcharColumn(stripQuotes(col.getColumnName()), col.getDataType().toString(), maxLen, offending);
                    }
                } else if (item instanceof MySqlAlterTableChangeColumn chgCol && chgCol.getNewColumnDefinition() != null) {
                    SQLColumnDefinition col = chgCol.getNewColumnDefinition();
                    if (col.getDataType() != null) {
                        inspectVarcharColumn(stripQuotes(col.getColumnName()), col.getDataType().toString(), maxLen, offending);
                    }
                }
            }
        }

        if (offending.isEmpty()) {
            Matcher m = PAT_VARCHAR.matcher(stmtSql);
            while (m.find()) {
                int len = Integer.parseInt(m.group(1));
                if (len > maxLen) {
                    offending.add("VARCHAR(" + len + ")");
                }
            }
        }

        if (!offending.isEmpty()) {
            addViolation(out, rule, stmtIndex, stmtSql,
                    "检测到超长变长字符定义 " + String.join("、", offending) + "，超过上限 " + maxLen,
                    "建议收缩 VARCHAR 长度至 " + maxLen + " 以内，或按需改用 TEXT 独立存储");
        }
    }

    private static void inspectVarcharColumn(String colName, String dataTypeSql, int maxLen, List<String> offending) {
        Matcher m = PAT_VARCHAR.matcher(dataTypeSql);
        if (m.find()) {
            int len = Integer.parseInt(m.group(1));
            if (len > maxLen) {
                offending.add("`" + colName + "`(" + len + ")");
            }
        }
    }

    private void checkMaxInItems(CustomPolicyDslRule rule, Map<String, Object> cfg,
                                 SQLStatement stmt, String stmtSql, int stmtIndex,
                                 List<Map<String, Object>> out) {
        int maxItems = extractIntConfig(cfg, 200, "maxItems", "max", "limit");
        List<Integer> exceededSizes = new ArrayList<>();
        stmt.accept(new SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLInListExpr x) {
                if (x.getTargetList() != null && x.getTargetList().size() > maxItems) {
                    exceededSizes.add(x.getTargetList().size());
                }
                return true;
            }
        });
        if (!exceededSizes.isEmpty()) {
            int maxObserved = Collections.max(exceededSizes);
            addViolation(out, rule, stmtIndex, stmtSql,
                    "IN 列表元素数量达到 " + maxObserved + " 项，超过规则上限 " + maxItems,
                    "建议拆分为多批查询、临时表 JOIN 或控制单次 IN 列表元素 <= " + maxItems);
        }
    }

    private void checkNamingRegex(CustomPolicyDslRule rule, Map<String, Object> cfg,
                                  SQLStatement stmt, String stmtSql, int stmtIndex,
                                  List<Map<String, Object>> out) {
        String patternStr = str(cfg.get("pattern") != null ? cfg.get("pattern") : cfg.get("regex"));
        if (patternStr.isEmpty()) return;
        String target = str(cfg.get("target")).toUpperCase(Locale.ROOT);
        if (target.isEmpty()) target = "TABLE";

        Pattern pattern = Pattern.compile(patternStr);
        List<String> badNames = new ArrayList<>();

        if (stmt instanceof SQLCreateTableStatement ct) {
            if ("TABLE".equals(target) || "ALL".equals(target)) {
                String tbl = stripQuotes(ct.getTableName());
                if (!tbl.isEmpty() && !pattern.matcher(tbl).matches()) {
                    badNames.add("表 `" + tbl + "`");
                }
            }
            if (ct.getTableElementList() != null) {
                for (SQLTableElement el : ct.getTableElementList()) {
                    if (("COLUMN".equals(target) || "ALL".equals(target)) && el instanceof SQLColumnDefinition col) {
                        String cn = stripQuotes(col.getColumnName());
                        if (!cn.isEmpty() && !pattern.matcher(cn).matches()) {
                            badNames.add("列 `" + cn + "`");
                        }
                    } else if ("INDEX".equals(target) || "ALL".equals(target)) {
                        String idxName = extractInlineIndexName(el);
                        if (!idxName.isEmpty() && !pattern.matcher(idxName).matches()) {
                            badNames.add("索引 `" + idxName + "`");
                        }
                    }
                }
            }
        } else if (stmt instanceof SQLCreateIndexStatement ci && ("INDEX".equals(target) || "ALL".equals(target))) {
            String idxName = ci.getName() != null ? stripQuotes(ci.getName().getSimpleName()) : "";
            if (!idxName.isEmpty() && !pattern.matcher(idxName).matches()) {
                badNames.add("索引 `" + idxName + "`");
            }
        } else if (stmt instanceof SQLAlterTableStatement alt && alt.getItems() != null) {
            for (SQLAlterTableItem item : alt.getItems()) {
                if (("COLUMN".equals(target) || "ALL".equals(target)) && item instanceof SQLAlterTableAddColumn addCol && addCol.getColumns() != null) {
                    for (SQLColumnDefinition col : addCol.getColumns()) {
                        String cn = stripQuotes(col.getColumnName());
                        if (!cn.isEmpty() && !pattern.matcher(cn).matches()) {
                            badNames.add("列 `" + cn + "`");
                        }
                    }
                } else if (("INDEX".equals(target) || "ALL".equals(target)) && item instanceof SQLAlterTableAddIndex addIdx) {
                    String idxName = addIdx.getName() != null ? stripQuotes(addIdx.getName().getSimpleName()) : "";
                    if (!idxName.isEmpty() && !pattern.matcher(idxName).matches()) {
                        badNames.add("索引 `" + idxName + "`");
                    }
                }
            }
        }

        if (!badNames.isEmpty()) {
            addViolation(out, rule, stmtIndex, stmtSql,
                    "对象命名不符合正则规范 `" + patternStr + "`：" + String.join("、", badNames),
                    "请按命名正则 `" + patternStr + "` 调整对应表/列/索引名称");
        }
    }

    private void checkForbiddenAstClause(CustomPolicyDslRule rule, Map<String, Object> cfg,
                                         SQLStatement stmt, String stmtSql, int stmtIndex,
                                         List<Map<String, Object>> out) {
        List<String> clauses = extractStringListFromConfig(cfg, "clauses", "clause");
        if (clauses.isEmpty()) return;

        List<String> matched = new ArrayList<>();
        for (String rawClause : clauses) {
            String clause = rawClause.trim().toUpperCase(Locale.ROOT);
            if (clause.isEmpty()) continue;
            if (matchesForbiddenClause(clause, stmt, stmtSql)) {
                matched.add(clause);
            }
        }

        if (!matched.isEmpty()) {
            addViolation(out, rule, stmtIndex, stmtSql,
                    "SQL 语句命中禁用语法子句：" + String.join("、", matched),
                    "请移除或改写被禁止的语法子句（" + String.join(", ", matched) + "）后再提交审核");
        }
    }

    private boolean matchesForbiddenClause(String clause, SQLStatement stmt, String stmtSql) {
        return switch (clause) {
            case "SELECT_STAR" -> {
                boolean[] found = {false};
                stmt.accept(new SQLASTVisitorAdapter() {
                    @Override
                    public boolean visit(SQLAllColumnExpr x) {
                        found[0] = true;
                        return false;
                    }
                });
                yield found[0] || Pattern.compile("(?i)\\bSELECT\\s+(?:DISTINCT\\s+)?(?:[\\w`\"$]+\\.)?\\*").matcher(stmtSql).find();
            }
            case "CROSS_JOIN" -> {
                boolean[] found = {false};
                stmt.accept(new SQLASTVisitorAdapter() {
                    @Override
                    public boolean visit(SQLJoinTableSource x) {
                        if (x.getJoinType() == SQLJoinTableSource.JoinType.CROSS_JOIN
                                || x.getJoinType() == SQLJoinTableSource.JoinType.COMMA) {
                            found[0] = true;
                            return false;
                        }
                        return true;
                    }
                });
                yield found[0] || Pattern.compile("(?i)\\bCROSS\\s+JOIN\\b").matcher(stmtSql).find();
            }
            case "NO_WHERE_DML" -> {
                if (stmt instanceof SQLUpdateStatement u) {
                    yield u.getWhere() == null || isAlwaysTrueExpr(u.getWhere());
                }
                if (stmt instanceof SQLDeleteStatement d) {
                    yield d.getWhere() == null || isAlwaysTrueExpr(d.getWhere());
                }
                yield false;
            }
            case "DROP_TABLE" -> stmt instanceof SQLDropTableStatement;
            case "TRUNCATE_TABLE" -> stmt instanceof SQLTruncateStatement;
            case "FOREIGN_KEY" -> {
                boolean[] found = {false};
                stmt.accept(new SQLASTVisitorAdapter() {
                    @Override
                    public boolean visit(SQLForeignKeyImpl x) {
                        found[0] = true;
                        return false;
                    }
                });
                yield found[0] || stmtSql.toUpperCase(Locale.ROOT).contains("FOREIGN KEY");
            }
            case "ORDER_BY_RAND" -> PAT_ORDER_BY_RAND.matcher(stmtSql).find();
            case "LEADING_WILDCARD_LIKE" -> PAT_LEADING_LIKE.matcher(stmtSql).find();
            case "NOT_IN" -> {
                boolean[] found = {false};
                stmt.accept(new SQLASTVisitorAdapter() {
                    @Override
                    public boolean visit(SQLInListExpr x) {
                        if (x.isNot()) {
                            found[0] = true;
                            return false;
                        }
                        return true;
                    }

                    @Override
                    public boolean visit(SQLInSubQueryExpr x) {
                        if (x.isNot()) {
                            found[0] = true;
                            return false;
                        }
                        return true;
                    }
                });
                yield found[0];
            }
            case "OR_IN_WHERE" -> {
                boolean[] found = {false};
                SQLExpr where = null;
                if (stmt instanceof SQLUpdateStatement u) where = u.getWhere();
                else if (stmt instanceof SQLDeleteStatement d) where = d.getWhere();
                else if (stmt instanceof SQLSelectStatement s && s.getSelect() != null
                        && s.getSelect().getQueryBlock() != null) {
                    where = s.getSelect().getQueryBlock().getWhere();
                }
                if (where != null) {
                    where.accept(new SQLASTVisitorAdapter() {
                        @Override
                        public boolean visit(SQLBinaryOpExpr x) {
                            if (x.getOperator() == SQLBinaryOperator.BooleanOr) {
                                found[0] = true;
                                return false;
                            }
                            return true;
                        }
                    });
                }
                yield found[0];
            }
            case "FLOAT_DOUBLE" -> {
                boolean[] found = {false};
                stmt.accept(new SQLASTVisitorAdapter() {
                    @Override
                    public boolean visit(SQLColumnDefinition x) {
                        if (x.getDataType() != null && x.getDataType().getName() != null) {
                            String dt = x.getDataType().getName().toUpperCase(Locale.ROOT);
                            if ("FLOAT".equals(dt) || "DOUBLE".equals(dt) || "REAL".equals(dt)) {
                                found[0] = true;
                                return false;
                            }
                        }
                        return true;
                    }
                });
                yield found[0];
            }
            case "OUTFILE_LOAD" -> PAT_OUTFILE_LOAD.matcher(stmtSql).find();
            case "GRANT_REVOKE" -> PAT_GRANT_REVOKE.matcher(stmtSql).find();
            case "DELETE_WITHOUT_LIMIT" -> stmt instanceof MySqlDeleteStatement md && md.getLimit() == null;
            default -> Pattern.compile("(?i)\\b" + Pattern.quote(clause.replace('_', ' ')) + "\\b")
                    .matcher(stripSqlLiteralsAndComments(stmtSql)).find();
        };
    }

    private void checkRequireComment(CustomPolicyDslRule rule, Map<String, Object> cfg,
                                     SQLStatement stmt, String stmtSql, int stmtIndex,
                                     Set<String> commentedTables,
                                     Map<String, Set<String>> commentedColsByTable,
                                     List<Map<String, Object>> out) {
        boolean reqTable = !cfg.containsKey("requireTableComment") || Boolean.TRUE.equals(cfg.get("requireTableComment"));
        boolean reqCol = !cfg.containsKey("requireColumnComment") || Boolean.TRUE.equals(cfg.get("requireColumnComment"));

        if (stmt instanceof SQLCreateTableStatement ct) {
            String tbl = stripQuotes(ct.getTableName());
            String tblNorm = tbl.toLowerCase(Locale.ROOT);
            List<String> problems = new ArrayList<>();

            if (reqTable) {
                boolean hasTableComment = (ct.getComment() != null && !stripQuotes(ct.getComment().toString()).isBlank())
                        || commentedTables.contains(tblNorm);
                if (!hasTableComment) {
                    problems.add("表 `" + tbl + "` 缺少表级 COMMENT");
                }
            }
            if (reqCol && ct.getTableElementList() != null) {
                List<String> missingCols = new ArrayList<>();
                Set<String> pgCols = commentedColsByTable.getOrDefault(tblNorm, Collections.emptySet());
                for (SQLTableElement el : ct.getTableElementList()) {
                    if (el instanceof SQLColumnDefinition col) {
                        String cn = stripQuotes(col.getColumnName());
                        boolean hasColComment = (col.getComment() != null && !stripQuotes(col.getComment().toString()).isBlank())
                                || pgCols.contains(cn.toLowerCase(Locale.ROOT));
                        if (!cn.isEmpty() && !hasColComment) {
                            missingCols.add("`" + cn + "`");
                        }
                    }
                }
                if (!missingCols.isEmpty()) {
                    problems.add("字段缺少 COMMENT：" + String.join("、", missingCols));
                }
            }
            if (!problems.isEmpty()) {
                addViolation(out, rule, stmtIndex, stmtSql,
                        String.join("；", problems),
                        "请为新建数据表及全部字段补充业务含义 COMMENT 注释");
            }
        } else if (stmt instanceof SQLAlterTableStatement alt && reqCol && alt.getItems() != null) {
            List<String> missingCols = new ArrayList<>();
            for (SQLAlterTableItem item : alt.getItems()) {
                if (item instanceof SQLAlterTableAddColumn addCol && addCol.getColumns() != null) {
                    for (SQLColumnDefinition col : addCol.getColumns()) {
                        String cn = stripQuotes(col.getColumnName());
                        if (!cn.isEmpty() && (col.getComment() == null || stripQuotes(col.getComment().toString()).isBlank())) {
                            missingCols.add("`" + cn + "`");
                        }
                    }
                }
            }
            if (!missingCols.isEmpty()) {
                addViolation(out, rule, stmtIndex, stmtSql,
                        "ALTER TABLE 新增字段缺少 COMMENT：" + String.join("、", missingCols),
                        "请为新增字段补充 COMMENT 业务注释");
            }
        }
    }

    private void evaluateRuleLexicalFallback(CustomPolicyDslRule rule, String kind, Map<String, Object> cfg,
                                             String sql, int stmtIndex, List<Map<String, Object>> out) {
        if ("MAX_VARCHAR_LEN".equals(kind)) {
            int maxLen = extractIntConfig(cfg, 512, "maxLength", "maxLen", "max");
            Matcher m = PAT_VARCHAR.matcher(sql);
            while (m.find()) {
                int len = Integer.parseInt(m.group(1));
                if (len > maxLen) {
                    addViolation(out, rule, stmtIndex, sql,
                            "检测到 VARCHAR(" + len + ") 超过上限 " + maxLen,
                            "建议收缩 VARCHAR 长度至 " + maxLen + " 以内");
                    break;
                }
            }
        } else if ("FORBIDDEN_AST_CLAUSE".equals(kind)) {
            List<String> clauses = extractStringListFromConfig(cfg, "clauses", "clause");
            String stripped = stripSqlLiteralsAndComments(sql);
            for (String rawClause : clauses) {
                String c = rawClause.trim().toUpperCase(Locale.ROOT);
                if ("SELECT_STAR".equals(c) && Pattern.compile("(?i)\\bSELECT\\s+\\*").matcher(stripped).find()) {
                    addViolation(out, rule, stmtIndex, sql, "检测到禁止的 SELECT *", "请显式列出查询字段");
                }
            }
        }
    }

    private void collectCrossStatementMetadata(String rawSql,
                                               List<SQLStatement> statements,
                                               Map<String, Integer> extraIndexesByTable,
                                               Set<String> commentedTables,
                                               Map<String, Set<String>> commentedColsByTable) {
        for (SQLStatement st : statements) {
            if (st instanceof SQLCreateIndexStatement ci && ci.getTableName() != null) {
                String tbl = stripQuotes(ci.getTableName()).toLowerCase(Locale.ROOT);
                extraIndexesByTable.merge(tbl, 1, Integer::sum);
            } else if (st instanceof SQLAlterTableStatement alt && alt.getItems() != null) {
                String tbl = stripQuotes(alt.getTableName()).toLowerCase(Locale.ROOT);
                for (SQLAlterTableItem item : alt.getItems()) {
                    if (item instanceof SQLAlterTableAddIndex) {
                        extraIndexesByTable.merge(tbl, 1, Integer::sum);
                    }
                }
            }
        }
        Matcher mt = PAT_PG_COMMENT_TABLE.matcher(rawSql);
        while (mt.find()) {
            commentedTables.add(normalizeTableName(mt.group(1)));
        }
        Matcher mc = PAT_PG_COMMENT_COL.matcher(rawSql);
        while (mc.find()) {
            String tbl = normalizeTableName(mc.group(1));
            String col = stripQuotes(mc.group(2)).toLowerCase(Locale.ROOT);
            commentedColsByTable.computeIfAbsent(tbl, k -> new HashSet<>()).add(col);
        }
    }

    // =========================================================================
    // 2. Fail-Closed 变更前镜像回滚快照与一键生成逆向回滚工单
    // =========================================================================

    public Map<String, Object> captureAndPersistRollbackSnapshot(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Map<String, Object> input = req != null ? req : Collections.emptyMap();
        String tenantId = resolveTenant(user);

        Long ticketId = parseLong(input.get("ticketId"));
        if (ticketId == null) {
            throw new BusinessException("A0400", "必须指定关联工单 ID（ticketId）");
        }

        SqlTicket ticket = sqlTicketMapper != null ? sqlTicketMapper.selectById(ticketId) : null;
        Long instanceId = parseLong(input.get("instanceId"));
        if (instanceId == null && ticket != null) {
            instanceId = ticket.getInstanceId();
        }
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定目标数据库实例 ID（instanceId）");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);

        String dbName = str(input.get("dbName"));
        if (dbName.isEmpty() && ticket != null && ticket.getDbName() != null) {
            dbName = ticket.getDbName().trim();
        }
        if (dbName.isEmpty() && instance.getDatabaseName() != null) {
            dbName = instance.getDatabaseName().trim();
        }
        if (dbName.isEmpty()) {
            throw new BusinessException("A0400", "必须指定目标数据库名（dbName）");
        }

        boolean isProd = "PROD".equalsIgnoreCase(instance.getEnv());
        boolean failClosed = input.containsKey("failClosed") || input.containsKey("failClosedOnProd")
                ? toBoolean(input.get("failClosed") != null ? input.get("failClosed") : input.get("failClosedOnProd"), isProd)
                : (isProd || (dmlBackupService != null && dmlBackupService.isFailClosedOnProd()));

        String rollbackSql = input.get("rollbackSql") != null ? String.valueOf(input.get("rollbackSql")).trim() : "";
        int statementCount = parseIntOrDefault(input.get("statementCount"), 0);
        int backedUpRows = parseIntOrDefault(input.get("backedUpRows"), 0);

        String dmlSql = input.get("dmlSql") != null ? String.valueOf(input.get("dmlSql")).trim()
                : (input.get("sql") != null ? String.valueOf(input.get("sql")).trim() : "");
        boolean applyChanges = toBoolean(input.get("applyChanges"), false);

        if (rollbackSql.isEmpty() && !dmlSql.isEmpty()) {
            // 通过 DmlBackupService 实时采集前镜像（生产环境开启 Fail-Closed 时任何镜像失败均直接阻断！）
            DmlBackupService.Session session = new DmlBackupService.Session(
                    instance.getDbType() != null ? instance.getDbType() : "mysql",
                    10_000, 50_000, failClosed);
            List<String> statements = SqlSplitUtils.split(dmlSql, instance.getDbType());
            if (statements.isEmpty()) {
                throw new BusinessException("A0400", "未检测到可执行 DML 语句，无法采集前镜像回滚快照");
            }
            String safeDb = JdbcUrlSecurityValidator.validateDbName(dbName);
            String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(instance.getDbType(), instance.getJdbcUrl(), safeDb);
            String pwd = dbInstanceService.resolvePassword(instance);
            try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), pwd, 30)) {
                for (String single : statements) {
                    String cleaned = SqlQueryService.stripLeadingComments(single);
                    if (cleaned.isEmpty()) continue;
                    if (applyChanges) {
                        session.executeWithBackupPolicy(conn, cleaned, 30, failClosed);
                    } else {
                        session.capturePreImageOnly(conn, cleaned, 30, failClosed);
                    }
                }
            } catch (DmlBackupService.FailClosedBackupException fce) {
                throw new BusinessException("A0409", fce.getMessage());
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                if (failClosed) {
                    throw new BusinessException("A0409", "【Fail-Closed 阻断】前镜像回滚快照采集失败，已中止变更：" + e.getMessage());
                }
                throw new BusinessException("A0500", "采集前镜像回滚快照失败");
            }
            rollbackSql = session.buildScript(ticketId);
            statementCount = session.getBackedUpStatements();
            backedUpRows = session.getTotalRows();
        } else if (rollbackSql.isEmpty() && sqlTicketDetailMapper != null) {
            SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(
                    new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"));
            if (detail != null && detail.getAutoRollbackSql() != null && !detail.getAutoRollbackSql().isBlank()) {
                rollbackSql = detail.getAutoRollbackSql().trim();
            } else if (detail != null && detail.getRollbackSqlText() != null && !detail.getRollbackSqlText().isBlank()) {
                rollbackSql = detail.getRollbackSqlText().trim();
            }
        }

        if (rollbackSql.isEmpty()) {
            if (failClosed) {
                throw new BusinessException("A0409", "【Fail-Closed 阻断】未能生成有效的变更前镜像回滚 SQL，已拒绝放行");
            }
            throw new BusinessException("A0400", "必须提供回滚脚本（rollbackSql）或待采集的 DML 语句（dmlSql）");
        }

        if (statementCount <= 0) {
            statementCount = countExecutableStatements(rollbackSql, instance.getDbType());
        }
        if (backedUpRows <= 0) {
            backedUpRows = estimateBackedUpRows(rollbackSql, statementCount);
        }

        String sha256 = sha256Hex(rollbackSql);
        Date now = Date.from(clock.instant());

        TicketRollbackSnapshot snapshot = TicketRollbackSnapshot.builder()
                .tenantId(tenantId)
                .ticketId(ticketId)
                .instanceId(instance.getId())
                .dbName(dbName)
                .statementCount(statementCount)
                .backedUpRows(backedUpRows)
                .failClosedEnforced(failClosed ? 1 : 0)
                .rollbackSql(rollbackSql)
                .snapshotSha256(sha256)
                .status("READY")
                .createdAt(now)
                .build();

        rollbackSnapshotMapper.insert(snapshot);
        return toSnapshotView(snapshot, instance);
    }

    public List<Map<String, Object>> listTicketRollbackSnapshots(SysUser user, Long ticketId) {
        requireUser(user);
        String tenantId = resolveTenant(user);
        QueryWrapper<TicketRollbackSnapshot> qw = new QueryWrapper<TicketRollbackSnapshot>()
                .eq("tenant_id", tenantId);
        if (ticketId != null) {
            qw.eq("ticket_id", ticketId);
        }
        qw.orderByDesc("created_at").orderByDesc("id");

        List<TicketRollbackSnapshot> rows = safeList(rollbackSnapshotMapper.selectList(qw));
        Map<Long, DbInstance> instMap = new HashMap<>();
        if (dbInstanceMapper != null) {
            for (DbInstance inst : safeList(dbInstanceMapper.selectList(
                    new QueryWrapper<DbInstance>().eq("tenant_id", tenantId)))) {
                if (inst != null && inst.getId() != null) instMap.put(inst.getId(), inst);
            }
        }

        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (TicketRollbackSnapshot snap : rows) {
            out.add(toSnapshotView(snap, instMap.get(snap.getInstanceId())));
        }
        return out;
    }

    public Map<String, Object> createReverseRestoreTicket(SysUser user, Long snapshotId) {
        requireUser(user);
        if (snapshotId == null) {
            throw new BusinessException("A0400", "回滚快照 ID 不能为空");
        }
        String tenantId = resolveTenant(user);
        TicketRollbackSnapshot snapshot = rollbackSnapshotMapper.selectOne(
                new QueryWrapper<TicketRollbackSnapshot>()
                        .eq("id", snapshotId)
                        .eq("tenant_id", tenantId)
                        .last("LIMIT 1"));
        if (snapshot == null) {
            throw new BusinessException("A0404", "回滚快照记录不存在或无权访问");
        }

        DbInstance instance = dbInstanceService.requireInstanceAccess(snapshot.getInstanceId(), user);

        if (snapshot.getRollbackSql() == null || snapshot.getRollbackSql().isBlank()) {
            throw new BusinessException("A0400", "该快照未包含可执行的逆向回滚 SQL");
        }

        // 强制核验 SHA-256 完整性指纹，防止快照回滚脚本被篡改
        String actualSha256 = sha256Hex(snapshot.getRollbackSql());
        if (snapshot.getSnapshotSha256() == null
                || !MessageDigest.isEqual(
                        snapshot.getSnapshotSha256().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                        actualSha256.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException("A0409",
                    "回滚快照 SHA-256 完整性校验失败（脚本摘要不匹配），已拒绝生成逆向恢复工单");
        }

        if ("RESTORE_TICKET_CREATED".equalsIgnoreCase(snapshot.getStatus()) && snapshot.getRestoreTicketId() != null) {
            throw new BusinessException("A0409",
                    "该回滚快照已生成逆向恢复工单 #" + snapshot.getRestoreTicketId() + "，请勿重复创建");
        }

        Instant now = clock.instant();
        Long restoreTicketId = IdWorker.getId();
        String businessKey = "ROLLBACK-" + snapshot.getTicketId() + "-" + (now.toEpochMilli() % 100000L);
        String applicantName = (user.getRealName() != null && !user.getRealName().isBlank())
                ? user.getRealName() : user.getUsername();
        String applicantIdCard = (user.getIdCard() != null && !user.getIdCard().isBlank())
                ? user.getIdCard() : user.getUsername();

        SqlTicket restoreTicket = new SqlTicket();
        restoreTicket.setId(restoreTicketId);
        restoreTicket.setTenantId(tenantId);
        restoreTicket.setBusinessKey(businessKey);
        restoreTicket.setInstanceId(snapshot.getInstanceId());
        restoreTicket.setDbName(snapshot.getDbName());
        restoreTicket.setApplicantIdCard(applicantIdCard);
        restoreTicket.setApplicantName(applicantName);
        restoreTicket.setType("DATA_RECOVERY");
        restoreTicket.setRiskLevel("PROD".equalsIgnoreCase(instance.getEnv()) ? "HIGH" : "MEDIUM");
        restoreTicket.setStatus("AUDITING");
        restoreTicket.setReason("基于前镜像快照 #" + snapshot.getId()
                + " 对原工单 #" + snapshot.getTicketId()
                + " 发起一键逆向回滚恢复（共 " + snapshot.getBackedUpRows() + " 行，SHA-256 完整性已核验）");
        restoreTicket.setCreateTime(LocalDateTime.ofInstant(now, ZoneOffset.UTC).format(CREATE_TIME_FMT));

        SqlTicketDetail restoreDetail = new SqlTicketDetail();
        restoreDetail.setId(IdWorker.getId());
        restoreDetail.setTenantId(tenantId);
        restoreDetail.setTicketId(restoreTicketId);
        restoreDetail.setSqlText(snapshot.getRollbackSql());
        restoreDetail.setAffectRowsEstimate(snapshot.getBackedUpRows() != null ? snapshot.getBackedUpRows() : 0);
        restoreDetail.setRollbackSqlText(snapshot.getRollbackSql());

        sqlTicketMapper.insert(restoreTicket);
        sqlTicketDetailMapper.insert(restoreDetail);

        snapshot.setRestoreTicketId(restoreTicketId);
        snapshot.setStatus("RESTORE_TICKET_CREATED");
        rollbackSnapshotMapper.updateById(snapshot);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("snapshotId", snapshot.getId());
        result.put("sourceTicketId", snapshot.getTicketId());
        result.put("restoreTicketId", restoreTicketId);
        result.put("restoreBusinessKey", businessKey);
        result.put("restoreTicketStatus", restoreTicket.getStatus());
        result.put("snapshotSha256", actualSha256);
        result.put("integrityVerified", true);
        result.put("status", snapshot.getStatus());
        result.put("statementCount", snapshot.getStatementCount());
        result.put("backedUpRows", snapshot.getBackedUpRows());
        result.put("snapshot", toSnapshotView(snapshot, instance));
        return result;
    }

    // =========================================================================
    // 内部辅助与验证工具
    // =========================================================================

    private void validateDslConfig(String dslKind, Map<String, Object> cfg) {
        if (cfg == null) {
            throw new BusinessException("A0400", "规则配置 dslConfig 不能为空");
        }
        switch (dslKind) {
            case "TABLE_REQUIRED_COLUMNS" -> {
                if (extractStringListFromConfig(cfg, "requiredColumns", "columns").isEmpty()) {
                    throw new BusinessException("A0400", "TABLE_REQUIRED_COLUMNS 规则必须配置非空 requiredColumns 列表");
                }
            }
            case "MAX_INDEX_COUNT" -> {
                int max = extractIntConfig(cfg, -1, "maxIndexes", "max", "limit");
                if (max < 0) {
                    throw new BusinessException("A0400", "MAX_INDEX_COUNT 规则必须配置非负整数 maxIndexes");
                }
            }
            case "MAX_VARCHAR_LEN" -> {
                int max = extractIntConfig(cfg, 0, "maxLength", "maxLen", "max");
                if (max <= 0) {
                    throw new BusinessException("A0400", "MAX_VARCHAR_LEN 规则必须配置正整数 maxLength");
                }
            }
            case "MAX_IN_ITEMS" -> {
                int max = extractIntConfig(cfg, 0, "maxItems", "max", "limit");
                if (max <= 0) {
                    throw new BusinessException("A0400", "MAX_IN_ITEMS 规则必须配置正整数 maxItems");
                }
            }
            case "NAMING_REGEX" -> {
                String patternStr = str(cfg.get("pattern") != null ? cfg.get("pattern") : cfg.get("regex"));
                if (patternStr.isEmpty() || patternStr.length() > 256) {
                    throw new BusinessException("A0400", "NAMING_REGEX 规则必须提供 1~256 字符的合法正则表达式 pattern");
                }
                try {
                    Pattern.compile(patternStr);
                } catch (Exception e) {
                    throw new BusinessException("A0400", "NAMING_REGEX 正则表达式语法无效：" + e.getMessage());
                }
            }
            case "FORBIDDEN_AST_CLAUSE" -> {
                if (extractStringListFromConfig(cfg, "clauses", "clause").isEmpty()) {
                    throw new BusinessException("A0400", "FORBIDDEN_AST_CLAUSE 规则必须配置至少一个禁用子句 clauses");
                }
            }
            case "REQUIRE_COMMENT" -> {
                // requireTableComment / requireColumnComment 均默认为 true
            }
            default -> throw new BusinessException("A0400", "不支持的声明式规则类型：" + dslKind);
        }
    }

    private record ParsedBatch(DbType dbType, List<SQLStatement> statements) {
    }

    private ParsedBatch parseSqlStatementsBestEffort(String sql) {
        try {
            List<SQLStatement> stmts = SQLUtils.parseStatements(sql, DbType.mysql);
            if (stmts != null && !stmts.isEmpty()) {
                return new ParsedBatch(DbType.mysql, stmts);
            }
        } catch (Exception ignored) {
        }
        try {
            List<SQLStatement> stmts = SQLUtils.parseStatements(sql, DbType.postgresql);
            if (stmts != null && !stmts.isEmpty()) {
                return new ParsedBatch(DbType.postgresql, stmts);
            }
        } catch (Exception ignored) {
        }
        return new ParsedBatch(DbType.mysql, Collections.emptyList());
    }

    private static String extractInlineIndexName(SQLTableElement el) {
        if (el instanceof MySqlUnique uk && uk.getName() != null) {
            return stripQuotes(uk.getName().getSimpleName());
        }
        if (el instanceof MySqlKey key && !(el instanceof MySqlPrimaryKey) && key.getName() != null) {
            return stripQuotes(key.getName().getSimpleName());
        }
        if (el instanceof SQLUnique uk && !(el instanceof SQLPrimaryKey) && uk.getName() != null) {
            return stripQuotes(uk.getName().getSimpleName());
        }
        return "";
    }

    private static boolean isAlwaysTrueExpr(SQLExpr where) {
        if (where instanceof SQLBooleanExpr b && Boolean.TRUE.equals(b.getBooleanValue())) {
            return true;
        }
        if (where instanceof SQLBinaryOpExpr bin) {
            if (bin.getOperator() == SQLBinaryOperator.Equality
                    && bin.getLeft() instanceof SQLIntegerExpr l
                    && bin.getRight() instanceof SQLIntegerExpr r
                    && Objects.equals(l.getNumber(), r.getNumber())) {
                return true;
            }
            if (bin.getOperator() == SQLBinaryOperator.BooleanOr) {
                return isAlwaysTrueExpr(bin.getLeft()) || isAlwaysTrueExpr(bin.getRight());
            }
        }
        return false;
    }

    private static String stripSqlLiteralsAndComments(String sql) {
        if (sql == null) return "";
        String noLineComments = sql.replaceAll("--[^\\r\\n]*", " ");
        String noBlockComments = noLineComments.replaceAll("/\\*[\\s\\S]*?\\*/", " ");
        return noBlockComments.replaceAll("'(?:''|[^'])*'", "''");
    }

    private void addViolation(List<Map<String, Object>> out, CustomPolicyDslRule rule,
                              int stmtIndex, String stmtSql, String message, String suggestion) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ruleId", rule.getId());
        v.put("ruleCode", rule.getRuleCode());
        v.put("title", rule.getTitle());
        v.put("dslKind", rule.getDslKind());
        v.put("category", rule.getCategory());
        v.put("severity", rule.getSeverity());
        v.put("statementIndex", stmtIndex);
        v.put("sqlSnippet", snippet(stmtSql));
        v.put("message", message);
        v.put("suggestion", suggestion);
        out.add(v);
    }

    private Map<String, Object> toRuleView(CustomPolicyDslRule r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("tenantId", r.getTenantId());
        m.put("ruleCode", r.getRuleCode());
        m.put("title", r.getTitle());
        m.put("category", r.getCategory());
        m.put("severity", r.getSeverity());
        m.put("envScope", r.getEnvScope());
        m.put("dslKind", r.getDslKind());
        m.put("dslConfigJson", r.getDslConfigJson());
        m.put("dslConfig", parseConfigMap(r.getDslConfigJson()));
        m.put("positiveSamplesJson", r.getPositiveSamplesJson());
        m.put("positiveSamples", parseStringList(r.getPositiveSamplesJson()));
        m.put("negativeSamplesJson", r.getNegativeSamplesJson());
        m.put("negativeSamples", parseStringList(r.getNegativeSamplesJson()));
        m.put("enabled", Integer.valueOf(1).equals(r.getEnabled()));
        m.put("lastTestPassed", r.getLastTestPassed());
        m.put("createdBy", r.getCreatedBy());
        m.put("createdAt", r.getCreatedAt());
        m.put("updatedAt", r.getUpdatedAt());
        return m;
    }

    private Map<String, Object> toSnapshotView(TicketRollbackSnapshot s, DbInstance inst) {
        String actualSha = s.getRollbackSql() != null ? sha256Hex(s.getRollbackSql()) : "";
        boolean integrityVerified = s.getSnapshotSha256() != null
                && !s.getSnapshotSha256().isBlank()
                && s.getSnapshotSha256().equalsIgnoreCase(actualSha);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("tenantId", s.getTenantId());
        m.put("ticketId", s.getTicketId());
        m.put("instanceId", s.getInstanceId());
        m.put("instanceName", inst != null && inst.getName() != null ? inst.getName() : ("实例 #" + s.getInstanceId()));
        m.put("env", inst != null && inst.getEnv() != null ? inst.getEnv() : "");
        m.put("dbName", s.getDbName());
        m.put("statementCount", s.getStatementCount());
        m.put("backedUpRows", s.getBackedUpRows());
        m.put("failClosedEnforced", Integer.valueOf(1).equals(s.getFailClosedEnforced()));
        m.put("rollbackSql", s.getRollbackSql());
        m.put("snapshotSha256", s.getSnapshotSha256());
        m.put("integrityVerified", integrityVerified);
        m.put("restoreTicketId", s.getRestoreTicketId());
        m.put("status", s.getStatus());
        m.put("createdAt", s.getCreatedAt());
        return m;
    }

    private static int countExecutableStatements(String rollbackSql, String dbType) {
        List<String> parts = SqlSplitUtils.split(rollbackSql, dbType);
        int count = 0;
        for (String p : parts) {
            if (!SqlQueryService.stripLeadingComments(p).isEmpty()) {
                count++;
            }
        }
        return count;
    }

    private static int estimateBackedUpRows(String rollbackSql, int statementCount) {
        Matcher m = PAT_BACKUP_ROWS_COMMENT.matcher(rollbackSql);
        int sum = 0;
        boolean found = false;
        while (m.find()) {
            found = true;
            sum += Integer.parseInt(m.group(1));
        }
        return found ? sum : Math.max(0, statementCount);
    }

    private Map<String, Object> parseConfigMap(Object raw) {
        if (raw == null) return new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) return new LinkedHashMap<>();
        try {
            Map<String, Object> parsed = objectMapper.readValue(text, new TypeReference<Map<String, Object>>() {});
            return parsed != null ? parsed : new LinkedHashMap<>();
        } catch (Exception e) {
            throw new BusinessException("A0400", "dslConfigJson 必须为合法的 JSON 对象");
        }
    }

    private List<String> parseStringList(Object raw) {
        if (raw == null) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        if (raw instanceof Collection<?> col) {
            for (Object o : col) {
                if (o != null && !String.valueOf(o).trim().isEmpty()) {
                    out.add(String.valueOf(o).trim());
                }
            }
            return out;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) return out;
        if (text.startsWith("[")) {
            try {
                List<Object> arr = objectMapper.readValue(text, new TypeReference<List<Object>>() {});
                if (arr != null) {
                    for (Object o : arr) {
                        if (o != null && !String.valueOf(o).trim().isEmpty()) {
                            out.add(String.valueOf(o).trim());
                        }
                    }
                }
                return out;
            } catch (Exception e) {
                throw new BusinessException("A0400", "样例列表 JSON 格式非法");
            }
        }
        out.add(text);
        return out;
    }

    private List<String> extractStringListFromConfig(Map<String, Object> cfg, String... keys) {
        for (String key : keys) {
            if (cfg.containsKey(key) && cfg.get(key) != null) {
                Object val = cfg.get(key);
                if (val instanceof Collection<?> col) {
                    List<String> out = new ArrayList<>();
                    for (Object o : col) {
                        if (o != null && !String.valueOf(o).trim().isEmpty()) out.add(String.valueOf(o).trim());
                    }
                    return out;
                }
                String s = String.valueOf(val).trim();
                if (!s.isEmpty()) {
                    List<String> out = new ArrayList<>();
                    for (String tok : s.split("[,;]+")) {
                        if (!tok.trim().isEmpty()) out.add(tok.trim());
                    }
                    return out;
                }
            }
        }
        return Collections.emptyList();
    }

    private int extractIntConfig(Map<String, Object> cfg, int defaultVal, String... keys) {
        for (String key : keys) {
            if (cfg.containsKey(key) && cfg.get(key) != null) {
                Object v = cfg.get(key);
                if (v instanceof Number n) return n.intValue();
                try {
                    return Integer.parseInt(String.valueOf(v).trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return defaultVal;
    }

    private void requireUser(SysUser user) {
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
    }

    private void requirePolicyAdminRole(SysUser user) {
        if (!privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA", "SECURITY_ADMIN", "DEV_LEAD")) {
            throw new BusinessException("A0301", "权限不足：仅管理员、DBA、安全管理员或研发负责人可维护策略规则");
        }
    }

    private String toJsonQuietly(Object obj, String fallback) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String resolveTenant(SysUser user) {
        if (user != null && user.getTenantId() != null && !user.getTenantId().isBlank()) {
            return user.getTenantId().trim();
        }
        String ctx = TenantContextHolder.getTenantId();
        return (ctx != null && !ctx.isBlank()) ? ctx.trim() : "1";
    }

    public static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((text != null ? text : "").getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 digest unavailable", e);
        }
    }

    private static String stripQuotes(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.length() >= 2 && ((s.startsWith("`") && s.endsWith("`"))
                || (s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("'") && s.endsWith("'")))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    private static String normalizeTableName(String raw) {
        String s = stripQuotes(raw);
        int dot = s.lastIndexOf('.');
        if (dot >= 0 && dot < s.length() - 1) {
            s = s.substring(dot + 1);
        }
        return stripQuotes(s).toLowerCase(Locale.ROOT);
    }

    private static String snippet(String sql) {
        if (sql == null) return "";
        String one = sql.replaceAll("\\s+", " ").trim();
        return one.length() > 160 ? one.substring(0, 157) + "..." : one;
    }

    private static <T> List<T> safeList(List<T> list) {
        return list != null ? list : Collections.emptyList();
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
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
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static boolean toBoolean(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) return true;
        if ("false".equals(s) || "0".equals(s) || "no".equals(s)) return false;
        return def;
    }

    private static int toIntFlag(Object v, int def) {
        return toBoolean(v, def == 1) ? 1 : 0;
    }
}
