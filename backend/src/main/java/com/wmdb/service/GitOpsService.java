package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLBooleanExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntegerExpr;
import com.alibaba.druid.sql.ast.statement.*;
import com.alibaba.druid.sql.dialect.mysql.ast.MySqlKey;
import com.alibaba.druid.sql.dialect.mysql.ast.MySqlPrimaryKey;
import com.alibaba.druid.sql.dialect.mysql.ast.MySqlUnique;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlDeleteStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlUpdateStatement;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.GitOpsWebhookConfigMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.GitOpsWebhookConfig;
import com.wmdb.model.SqlTicket;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.OutboundUrlValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitOps 变更流水线集成与 PR/MR SQL 自动审核服务（F15 + Flagship #8）
 * <p>
 * 支持 GitHub Pull Request（opened / synchronize）与 GitLab Merge Request Hook 事件：
 * 1. HMAC-SHA256 / X-Gitlab-Token 常量时间签名校验；
 * 2. 自动提取变更 SQL（支持 sql_content、sql_files、PR/MR diff 文件补丁与 Markdown 代码块）；
 * 3. 执行多维度 SQL 审核评分（锁表风险、无 WHERE 删改、DDL 规范与索引建议），输出结构化 Markdown 评审表格；
 * 4. 若配置回调 API 与令牌，经 OutboundUrlValidator SSRF 校验后自动回写 PR/MR 评论与 Commit Status。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GitOpsService {

    private static final Pattern SQL_CODE_BLOCK = Pattern.compile("```sql\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);
    private static final Set<String> GITHUB_REVIEW_ACTIONS = Set.of("opened", "synchronize", "reopened", "edited");
    private static final Set<String> GITLAB_REVIEW_ACTIONS = Set.of("open", "update", "reopen");

    private static final Pattern PAT_LOCK_TABLES = Pattern.compile("(?i)^\\s*LOCK\\s+TABLES\\b");
    private static final Pattern PAT_OPTIMIZE_TABLE = Pattern.compile("(?i)^\\s*OPTIMIZE\\s+TABLE\\b");
    private static final Pattern PAT_GRANT_REVOKE = Pattern.compile("(?i)^\\s*(?:GRANT|REVOKE|CREATE\\s+USER|ALTER\\s+USER|DROP\\s+USER|SET\\s+PASSWORD)\\b");
    private static final Pattern PAT_OUTFILE_LOAD = Pattern.compile("(?i)\\bINTO\\s+(?:OUTFILE|DUMPFILE)\\b|\\bLOAD\\s+DATA\\b");
    private static final Pattern PAT_SELECT_STAR = Pattern.compile("(?i)\\bSELECT\\s+(?:DISTINCT\\s+)?(?:[\\w`\"$]+\\.)?\\*");
    private static final Pattern PAT_LEADING_LIKE = Pattern.compile("(?i)\\bLIKE\\s+'%");
    private static final Pattern PAT_ORDER_BY_RAND = Pattern.compile("(?i)\\bORDER\\s+BY\\s+RAND\\s*\\(");
    private static final Pattern PAT_NOT_IN = Pattern.compile("(?i)\\bNOT\\s+IN\\s*\\(");
    private static final Pattern PAT_ALTER_DROP_COL = Pattern.compile("(?i)\\bALTER\\s+TABLE\\b[^;]*\\bDROP\\s+(?:COLUMN\\s+)?[`\"\\w]+");
    private static final Pattern PAT_ALTER_MODIFY_COL = Pattern.compile("(?i)\\bALTER\\s+TABLE\\b[^;]*\\b(?:MODIFY|CHANGE)\\s+(?:COLUMN\\s+)?");
    private static final Pattern PAT_ALTER_ADD_INDEX = Pattern.compile("(?i)(?:\\bALTER\\s+TABLE\\b[^;]*\\bADD\\s+(?:UNIQUE\\s+|FULLTEXT\\s+)?(?:INDEX|KEY)\\b|\\bCREATE\\s+(?:UNIQUE\\s+)?INDEX\\b)");
    private static final Pattern PAT_VARCHAR_LEN = Pattern.compile("(?i)\\bVARCHAR2?\\s*\\(\\s*(\\d+)\\s*\\)");
    private static final Pattern PAT_WHERE_ALWAYS_TRUE = Pattern.compile("(?i)\\b(?:WHERE|OR)\\s+(?:1\\s*=\\s*1|TRUE|'1'\\s*=\\s*'1')");

    private final GitOpsWebhookConfigMapper configMapper;
    private final TicketService ticketService;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final ObjectMapper objectMapper;
    private final OutboundUrlValidator outboundUrlValidator;

    @Autowired(required = false)
    private SqlAuditRuleEngine sqlAuditRuleEngine;

    @Autowired(required = false)
    private DbInstanceMapper dbInstanceMapper;

    private RestTemplate restTemplate = new RestTemplate(OutboundUrlValidator.createNoRedirectRequestFactory(5000, 10000));

    public void setRestTemplate(RestTemplate restTemplate) {
        if (restTemplate != null) {
            this.restTemplate = restTemplate;
        }
    }

    public void setSqlAuditRuleEngine(SqlAuditRuleEngine sqlAuditRuleEngine) {
        this.sqlAuditRuleEngine = sqlAuditRuleEngine;
    }

    public void setDbInstanceMapper(DbInstanceMapper dbInstanceMapper) {
        this.dbInstanceMapper = dbInstanceMapper;
    }

    public List<Map<String, Object>> listConfigs() {
        List<GitOpsWebhookConfig> list = configMapper.selectList(new QueryWrapper<GitOpsWebhookConfig>()
                .eq("tenant_id", currentTenant())
                .orderByDesc("id"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (GitOpsWebhookConfig c : list) {
            out.add(toSafeView(c));
        }
        return out;
    }

    public Map<String, Object> saveConfig(Map<String, Object> req) {
        String name = str(req.get("name"));
        String provider = str(req.get("provider")).toUpperCase(Locale.ROOT);
        if (provider.isEmpty()) provider = "GITHUB";
        if (!"GITHUB".equals(provider) && !"GITLAB".equals(provider)) {
            throw new BusinessException("A0400", "GitOps 平台仅支持 GITHUB 或 GITLAB");
        }
        String repo = str(req.get("repoFullName"));
        if (name.isEmpty() || repo.isEmpty()) {
            throw new BusinessException("A0400", "配置名称与仓库标识（如 owner/repo）不能为空");
        }
        Long instanceId = req.get("instanceId") != null ? Long.parseLong(String.valueOf(req.get("instanceId"))) : null;
        String dbName = str(req.get("dbName"));
        if (instanceId == null || dbName.isEmpty()) {
            throw new BusinessException("A0400", "必须指定目标实例与数据库名称");
        }

        Long id = req.get("id") != null && !String.valueOf(req.get("id")).isBlank()
                ? Long.parseLong(String.valueOf(req.get("id"))) : null;
        GitOpsWebhookConfig entity = id != null ? configMapper.selectById(id) : null;
        boolean isNew = (entity == null);
        if (isNew) {
            entity = new GitOpsWebhookConfig();
            entity.setTenantId(currentTenant());
            entity.setCreatedAt(new Date());
        } else if (!currentTenant().equals(normTenant(entity.getTenantId()))) {
            throw new BusinessException("A0404", "GitOps 配置不存在或无权修改");
        }

        entity.setName(name);
        entity.setProvider(provider);
        entity.setRepoFullName(repo);
        entity.setTargetBranch(str(req.get("targetBranch")).isEmpty() ? "main" : str(req.get("targetBranch")));
        entity.setApiBaseUrl(str(req.get("apiBaseUrl")).isEmpty()
                ? ("GITHUB".equals(provider) ? "https://api.github.com" : "https://gitlab.com/api/v4")
                : str(req.get("apiBaseUrl")));
        entity.setInstanceId(instanceId);
        entity.setDbName(dbName);
        entity.setSqlPathPattern(str(req.get("sqlPathPattern")).isEmpty() ? ".*\\.sql$" : str(req.get("sqlPathPattern")));
        entity.setSubmitterUsername(str(req.get("submitterUsername")).isEmpty() ? "admin" : str(req.get("submitterUsername")));
        entity.setEnabled(req.get("enabled") == null || Boolean.parseBoolean(String.valueOf(req.get("enabled"))));

        String rawSecret = str(req.get("secret"));
        if (!rawSecret.isEmpty() && !rawSecret.contains("****")) {
            entity.setSecretCipher(dbCredentialCrypto.encrypt(rawSecret));
        } else if (isNew && (entity.getSecretCipher() == null || entity.getSecretCipher().isEmpty())) {
            throw new BusinessException("A0400", "新建 GitOps Webhook 配置必须提供签名密钥 Secret");
        }

        String rawToken = str(req.get("apiToken"));
        if (!rawToken.isEmpty() && !rawToken.contains("****")) {
            entity.setApiTokenCipher(dbCredentialCrypto.encrypt(rawToken));
        }

        if (isNew) {
            configMapper.insert(entity);
        } else {
            configMapper.updateById(entity);
        }
        return toSafeView(entity);
    }

    public void deleteConfig(Long id) {
        if (id == null) return;
        configMapper.delete(new QueryWrapper<GitOpsWebhookConfig>()
                .eq("id", id)
                .eq("tenant_id", currentTenant()));
    }

    /**
     * 处理 GitHub Webhook（支持 pull_request opened/synchronize 与 push，校验 X-Hub-Signature-256）
     */
    public Map<String, Object> handleGitHubWebhook(String signatureHeader, String eventType, String rawBody) {
        JsonNode payload = parseJson(rawBody);
        String repo = payload.path("repository").path("full_name").asText("");
        if (repo.isEmpty()) {
            throw new BusinessException("A0400", "GitHub Webhook 报文缺少 repository.full_name");
        }
        GitOpsWebhookConfig cfg = findMatchingConfig("GITHUB", repo);
        String secret = decryptSafe(cfg.getSecretCipher());
        if (!verifyGitHubSignature(secret, rawBody, signatureHeader)) {
            throw new BusinessException("A0301", "GitHub Webhook HMAC-SHA256 签名校验失败");
        }

        boolean isPrEvent = "pull_request".equalsIgnoreCase(eventType) || payload.has("pull_request");
        if (isPrEvent) {
            String action = payload.path("action").asText("").trim().toLowerCase(Locale.ROOT);
            if (!action.isEmpty() && !GITHUB_REVIEW_ACTIONS.contains(action)) {
                return Map.of("accepted", true, "skipped", true,
                        "message", "忽略无需审核的 Pull Request 动作：" + action);
            }
        }

        String prNumber = payload.path("pull_request").path("number").asText(payload.path("number").asText(""));
        String commitSha = payload.path("pull_request").path("head").path("sha").asText(
                payload.path("after").asText(payload.path("head_commit").path("id").asText("")));
        String title = payload.path("pull_request").path("title").asText(
                payload.path("head_commit").path("message").asText("GitHub SQL 变更"));
        String body = payload.path("pull_request").path("body").asText("");
        String sql = extractSqlFromPayload(payload, body, cfg.getSqlPathPattern());
        if (sql.isBlank()) {
            return Map.of("accepted", true, "skipped", true, "message", "未在 PR/Push 事件中检测到待审核的 SQL 内容");
        }

        return reviewSubmitAndWriteBack(cfg, "GitHub", prNumber, commitSha, title, sql);
    }

    /**
     * 处理 GitLab Webhook（支持 Merge Request Hook 与 Push Hook，常量时间校验 X-Gitlab-Token）
     */
    public Map<String, Object> handleGitLabWebhook(String tokenHeader, String eventType, String rawBody) {
        JsonNode payload = parseJson(rawBody);
        String repo = payload.path("project").path("path_with_namespace").asText("");
        if (repo.isEmpty()) {
            throw new BusinessException("A0400", "GitLab Webhook 报文缺少 project.path_with_namespace");
        }
        GitOpsWebhookConfig cfg = findMatchingConfig("GITLAB", repo);
        String secret = decryptSafe(cfg.getSecretCipher());
        if (!constantTimeEquals(secret, tokenHeader)) {
            throw new BusinessException("A0301", "GitLab Webhook Token 校验失败");
        }

        boolean isMrEvent = "Merge Request Hook".equalsIgnoreCase(eventType)
                || "merge_request".equalsIgnoreCase(payload.path("object_kind").asText(""));
        if (isMrEvent) {
            String action = payload.path("object_attributes").path("action").asText("").trim().toLowerCase(Locale.ROOT);
            if (!action.isEmpty() && !GITLAB_REVIEW_ACTIONS.contains(action)) {
                return Map.of("accepted", true, "skipped", true,
                        "message", "忽略无需审核的 Merge Request 动作：" + action);
            }
        }

        String mrIid = payload.path("object_attributes").path("iid").asText("");
        String commitSha = payload.path("object_attributes").path("last_commit").path("id").asText(
                payload.path("after").asText(""));
        String title = payload.path("object_attributes").path("title").asText("GitLab MR SQL 变更");
        String desc = payload.path("object_attributes").path("description").asText("");
        String sql = extractSqlFromPayload(payload, desc, cfg.getSqlPathPattern());
        if (sql.isBlank()) {
            return Map.of("accepted", true, "skipped", true, "message", "未在 GitLab MR/Push 事件中检测到待审核的 SQL 内容");
        }

        return reviewSubmitAndWriteBack(cfg, "GitLab", mrIid, commitSha, title, sql);
    }

    /**
     * 对指定 SQL 脚本执行多维度审核评分，生成结构化评审报告与 Markdown 表格（供 PR 机器人与 OpenAPI CI 门禁共用）
     */
    public Map<String, Object> reviewSql(String sqlText, String dialect, String env) {
        Map<String, Object> report = reviewSqlStandalone(sqlText, dialect, env);
        // 若注入了租户可配置规则引擎，合并额外规则发现项（去重）
        if (sqlAuditRuleEngine != null && sqlText != null && !sqlText.isBlank()) {
            try {
                SqlAuditRuleEngine.AuditReport engineReport = sqlAuditRuleEngine.evaluate(sqlText, dialect, env);
                if (engineReport != null && engineReport.getViolations() != null && !engineReport.getViolations().isEmpty()) {
                    mergeEngineViolations(report, engineReport.getViolations(), dialect, env);
                }
            } catch (Exception ex) {
                log.debug("GitOps 合并自定义审核规则时降级为内置评审器: {}", ex.getMessage());
            }
        }
        return report;
    }

    /**
     * 无外部依赖的离线 SQL 审核评分核心（锁表风险 / 无 WHERE 删改 / DDL 规范 / 索引建议）
     */
    public static Map<String, Object> reviewSqlStandalone(String sqlText, String dialect, String env) {
        String normDialect = (dialect != null && !dialect.isBlank()) ? dialect.trim().toLowerCase(Locale.ROOT) : "mysql";
        String normEnv = (env != null && !env.isBlank()) ? env.trim().toUpperCase(Locale.ROOT) : "PROD";
        boolean isProd = "PROD".equals(normEnv) || "PRODUCTION".equals(normEnv);

        List<Map<String, Object>> findings = new ArrayList<>();
        if (sqlText == null || sqlText.trim().isEmpty()) {
            return buildReviewResult(findings, 0, normDialect, normEnv);
        }

        DbType druidType = SqlQueryService.resolveDruidDbType(normDialect);
        List<SQLStatement> statements;
        try {
            statements = SQLUtils.parseStatements(sqlText, druidType);
        } catch (Exception e) {
            findings.add(makeFinding(
                    "SQL_SYNTAX_ERROR", "SQL 语法校验失败", "DDL_SPEC", "BLOCK", 1,
                    snippet(sqlText),
                    "SQL 语句存在语法错误，无法完成解析：" + sanitizeSingleLine(e.getMessage()),
                    "请检查关键字拼写、引号闭合、括号配对以及目标数据库方言语法。"
            ));
            return buildReviewResult(findings, 1, normDialect, normEnv);
        }

        int stmtIdx = 0;
        for (SQLStatement stmt : statements) {
            stmtIdx++;
            String stmtSql = SQLUtils.toSQLString(stmt, druidType).trim();
            analyzeStatementForPrReview(stmt, stmtSql, stmtIdx, isProd, normDialect, findings);
        }
        return buildReviewResult(findings, statements.size(), normDialect, normEnv);
    }

    private static void analyzeStatementForPrReview(SQLStatement stmt, String stmtSql, int idx,
                                                    boolean isProd, String dialect,
                                                    List<Map<String, Object>> findings) {
        // 1. 安全与显式锁表检查
        if (PAT_GRANT_REVOKE.matcher(stmtSql).find()) {
            findings.add(makeFinding("SEC_GRANT_REVOKE", "禁止直接变更权限或账号", "SECURITY", "BLOCK", idx,
                    snippet(stmtSql), "检测到 GRANT/REVOKE 或账号管理语句，不允许在代码变更流水线中直接执行。",
                    "请走平台权限申请与账号治理审批流程。"));
        }
        if (PAT_OUTFILE_LOAD.matcher(stmtSql).find()) {
            findings.add(makeFinding("SEC_OUTFILE_LOAD", "禁止文件读写操作", "SECURITY", "BLOCK", idx,
                    snippet(stmtSql), "检测到 INTO OUTFILE / DUMPFILE / LOAD DATA 文件读写语句。",
                    "请使用受控的数据导入导出通道。"));
        }
        if (PAT_LOCK_TABLES.matcher(stmtSql).find()) {
            findings.add(makeFinding("LOCK_EXPLICIT_TABLE", "禁止显式锁表", "LOCK_RISK", "BLOCK", idx,
                    snippet(stmtSql), "检测到 LOCK TABLES 显式锁表操作，会直接阻塞线上读写业务。",
                    "请移除显式锁表语句，改用事务行级锁或在线无锁变更方案。"));
        }
        if (PAT_OPTIMIZE_TABLE.matcher(stmtSql).find()) {
            findings.add(makeFinding("LOCK_OPTIMIZE_TABLE", "表重组锁表风险", "LOCK_RISK", "WARN", idx,
                    snippet(stmtSql), "OPTIMIZE TABLE 会重建整表并持有元数据锁，易引起线上连接堆积。",
                    "请在低峰维护窗口使用在线无锁表重建策略执行。"));
        }

        // 2. 高危 DROP / TRUNCATE
        if (stmt instanceof SQLDropDatabaseStatement) {
            findings.add(makeFinding("DDL_DROP_DATABASE", "禁止删除整个数据库", "LOCK_RISK", "BLOCK", idx,
                    snippet(stmtSql), "严禁在变更流水线中执行 DROP DATABASE / DROP SCHEMA。",
                    "请立即移除删库语句。"));
        }
        if (stmt instanceof SQLDropTableStatement) {
            findings.add(makeFinding("DDL_DROP_TABLE", "高危删表操作", "LOCK_RISK", isProd ? "BLOCK" : "WARN", idx,
                    snippet(stmtSql), "检测到 DROP TABLE 删除整表操作，数据与依赖不可直接恢复。",
                    "生产环境建议先 RENAME TABLE 归档并观察周期后再由 DBA 清理。"));
        }
        if (stmt instanceof SQLTruncateStatement) {
            findings.add(makeFinding("DDL_TRUNCATE_TABLE", "高危清空表数据", "LOCK_RISK", isProd ? "BLOCK" : "WARN", idx,
                    snippet(stmtSql), "检测到 TRUNCATE TABLE，属于元数据锁操作且无法生成行级回滚脚本。",
                    "请改用带主键范围条件的分批 DELETE 或联系 DBA 在维护窗口处理。"));
        }

        // 3. UPDATE / DELETE 无 WHERE 或恒真条件
        if (stmt instanceof SQLUpdateStatement upd) {
            if (upd.getWhere() == null) {
                findings.add(makeFinding("DML_NO_WHERE", "UPDATE 缺少 WHERE 条件", "DML_SAFETY", "BLOCK", idx,
                        snippet(stmtSql), "UPDATE 语句未包含 WHERE 过滤条件，将全表覆盖更新所有数据并产生大规模行锁。",
                        "请补充精确的主键或索引 WHERE 过滤条件。"));
            } else if (isAlwaysTrueExpr(upd.getWhere(), stmtSql)) {
                findings.add(makeFinding("DML_WHERE_ALWAYS_TRUE", "UPDATE 条件恒为真", "DML_SAFETY", "BLOCK", idx,
                        snippet(stmtSql), "UPDATE 的 WHERE 条件为恒真表达式（如 1=1），等效于全表更新。",
                        "请移除恒真条件并明确业务过滤条件。"));
            } else {
                checkIndexAndQueryAdvice(stmtSql, idx, findings);
            }
            if (upd instanceof MySqlUpdateStatement myUpd && myUpd.getLimit() != null && myUpd.getOrderBy() == null) {
                findings.add(makeFinding("DML_LIMIT_WITHOUT_ORDER", "UPDATE LIMIT 缺少 ORDER BY", "DML_SAFETY", "WARN", idx,
                        snippet(stmtSql), "UPDATE 使用 LIMIT 但未指定 ORDER BY，可能导致主从复制数据不一致。",
                        "请补充按主键排序的 ORDER BY id 子句。"));
            }
            if (upd.getTableSource() instanceof SQLJoinTableSource) {
                findings.add(makeFinding("DML_MULTI_TABLE", "多表关联更新锁冲突风险", "LOCK_RISK", "WARN", idx,
                        snippet(stmtSql), "多表 JOIN UPDATE 在高并发下易触发死锁与长事务等待。",
                        "建议拆分为单表按主键分批更新。"));
            }
        }
        if (stmt instanceof SQLDeleteStatement del) {
            if (del.getWhere() == null) {
                findings.add(makeFinding("DML_NO_WHERE", "DELETE 缺少 WHERE 条件", "DML_SAFETY", "BLOCK", idx,
                        snippet(stmtSql), "DELETE 语句缺少 WHERE 条件，将清空整张表数据并造成严重锁表。",
                        "请补充精确的主键或索引 WHERE 过滤条件，大批量清理请按主键分批删除。"));
            } else if (isAlwaysTrueExpr(del.getWhere(), stmtSql)) {
                findings.add(makeFinding("DML_WHERE_ALWAYS_TRUE", "DELETE 条件恒为真", "DML_SAFETY", "BLOCK", idx,
                        snippet(stmtSql), "DELETE 的 WHERE 条件为恒真表达式（如 1=1），等效于清空整表。",
                        "请移除恒真条件并补充精确业务条件。"));
            } else {
                checkIndexAndQueryAdvice(stmtSql, idx, findings);
            }
            if (del instanceof MySqlDeleteStatement myDel && myDel.getLimit() != null && myDel.getOrderBy() == null) {
                findings.add(makeFinding("DML_LIMIT_WITHOUT_ORDER", "DELETE LIMIT 缺少 ORDER BY", "DML_SAFETY", "WARN", idx,
                        snippet(stmtSql), "DELETE 使用 LIMIT 但未指定 ORDER BY，存在主从数据偏差风险。",
                        "请补充按主键排序的 ORDER BY 子句。"));
            }
            if (del.getTableSource() instanceof SQLJoinTableSource || del.getFrom() instanceof SQLJoinTableSource) {
                findings.add(makeFinding("DML_MULTI_TABLE", "多表关联删除锁冲突风险", "LOCK_RISK", "WARN", idx,
                        snippet(stmtSql), "多表关联 DELETE 容易放大锁范围并阻塞在线业务。",
                        "建议拆分为单表按主键分批删除。"));
            }
        }
        if (stmt instanceof SQLInsertStatement ins) {
            if (ins.getColumns() == null || ins.getColumns().isEmpty()) {
                findings.add(makeFinding("DML_INSERT_NO_COLUMNS", "INSERT 未显式指定字段名", "DML_SAFETY", "WARN", idx,
                        snippet(stmtSql), "INSERT 语句未显式声明列名，后续加减列极易引发字段错位。",
                        "请在 INSERT INTO tbl(col1, col2) 中显式列出目标字段。"));
            }
        }

        // 4. SELECT 性能与索引建议
        if (stmt instanceof SQLSelectStatement) {
            if (PAT_SELECT_STAR.matcher(stmtSql).find()) {
                findings.add(makeFinding("INDEX_SELECT_STAR", "避免使用 SELECT *", "INDEX_ADVICE", "INFO", idx,
                        snippet(stmtSql), "SELECT * 会回表读取全部列，无法利用覆盖索引并增加网络开销。",
                        "请显式列出业务所需字段清单。"));
            }
            checkIndexAndQueryAdvice(stmtSql, idx, findings);
            if (PAT_ORDER_BY_RAND.matcher(stmtSql).find()) {
                findings.add(makeFinding("INDEX_ORDER_BY_RAND", "禁止 ORDER BY RAND()", "INDEX_ADVICE", "WARN", idx,
                        snippet(stmtSql), "ORDER BY RAND() 会触发全表扫描与临时表文件排序。",
                        "建议在业务侧生成随机主键区间后再按主键查询。"));
            }
        }

        // 5. CREATE TABLE 规范与索引建议
        if (stmt instanceof SQLCreateTableStatement ct) {
            inspectCreateTable(ct, stmtSql, idx, dialect, findings);
        }

        // 6. ALTER TABLE / CREATE INDEX 锁表风险与索引命名
        if (stmt instanceof SQLAlterTableStatement || stmt instanceof SQLCreateIndexStatement) {
            inspectAlterOrIndex(stmt, stmtSql, idx, findings);
        }
    }

    private static void checkIndexAndQueryAdvice(String stmtSql, int idx, List<Map<String, Object>> findings) {
        if (PAT_LEADING_LIKE.matcher(stmtSql).find()) {
            findings.add(makeFinding("INDEX_LEADING_WILDCARD", "左模糊查询无法命中索引", "INDEX_ADVICE", "WARN", idx,
                    snippet(stmtSql), "检测到 LIKE '%...' 前导通配符匹配，B-Tree 索引将失效并退化为全表扫描。",
                    "建议改为右模糊前缀匹配 LIKE 'xxx%'，或引入全文检索索引。"));
        }
        if (PAT_NOT_IN.matcher(stmtSql).find()) {
            findings.add(makeFinding("INDEX_NOT_IN", "NOT IN 存在 NULL 陷阱与索引退化风险", "INDEX_ADVICE", "INFO", idx,
                    snippet(stmtSql), "检测到 NOT IN 子句，当子查询包含 NULL 时结果异常且优化器效率较低。",
                    "建议改写为 NOT EXISTS 或 LEFT JOIN ... IS NULL。"));
        }
    }

    private static void inspectCreateTable(SQLCreateTableStatement ct, String stmtSql, int idx,
                                           String dialect, List<Map<String, Object>> findings) {
        String tableName = stripQuotes(ct.getTableName());
        boolean hasPk = false;
        boolean hasFk = false;
        int secondaryIndexes = 0;
        List<String> floatCols = new ArrayList<>();
        List<String> noCommentCols = new ArrayList<>();
        List<String> badIndexes = new ArrayList<>();

        if (ct.getTableElementList() != null) {
            for (SQLTableElement el : ct.getTableElementList()) {
                if (el instanceof SQLPrimaryKey || el instanceof MySqlPrimaryKey) {
                    hasPk = true;
                } else if (el instanceof SQLForeignKeyConstraint) {
                    hasFk = true;
                } else if (el instanceof SQLColumnDefinition col) {
                    String colName = stripQuotes(col.getColumnName());
                    for (SQLColumnConstraint c : col.getConstraints()) {
                        if (c instanceof SQLColumnPrimaryKey) {
                            hasPk = true;
                        }
                    }
                    if (col.getComment() == null || stripQuotes(col.getComment().toString()).isBlank()) {
                        if (colName != null && !colName.isEmpty()) noCommentCols.add(colName);
                    }
                    if (col.getDataType() != null) {
                        String dtName = col.getDataType().getName() != null
                                ? col.getDataType().getName().toUpperCase(Locale.ROOT) : "";
                        if ("FLOAT".equals(dtName) || "DOUBLE".equals(dtName)) {
                            floatCols.add(colName + "(" + dtName + ")");
                        }
                        Matcher vm = PAT_VARCHAR_LEN.matcher(col.getDataType().toString());
                        if (vm.find() && Integer.parseInt(vm.group(1)) > 2048) {
                            findings.add(makeFinding("DDL_VARCHAR_TOO_LONG", "VARCHAR 长度过大", "DDL_SPEC", "WARN", idx,
                                    snippet(stmtSql), "字段 `" + colName + "` 定义的 VARCHAR(" + vm.group(1) + ") 超过推荐上限 2048。",
                                    "超长文本建议改用 TEXT 类型并评估独立扩展表。"));
                        }
                    }
                } else if (el instanceof MySqlUnique uk) {
                    secondaryIndexes++;
                    String name = uk.getName() != null ? stripQuotes(uk.getName().getSimpleName()) : "";
                    if (!name.isEmpty() && !name.toLowerCase(Locale.ROOT).startsWith("uk_")) {
                        badIndexes.add(name + "(建议 uk_ 前缀)");
                    }
                } else if (el instanceof MySqlKey key && !(el instanceof MySqlPrimaryKey)) {
                    secondaryIndexes++;
                    String name = key.getName() != null ? stripQuotes(key.getName().getSimpleName()) : "";
                    if (!name.isEmpty() && !name.toLowerCase(Locale.ROOT).startsWith("idx_")) {
                        badIndexes.add(name + "(建议 idx_ 前缀)");
                    }
                } else if (el instanceof SQLUnique uk && !(el instanceof SQLPrimaryKey)) {
                    secondaryIndexes++;
                    String name = uk.getName() != null ? stripQuotes(uk.getName().getSimpleName()) : "";
                    if (!name.isEmpty() && !name.toLowerCase(Locale.ROOT).startsWith("uk_")) {
                        badIndexes.add(name + "(建议 uk_ 前缀)");
                    }
                }
            }
        }

        if (!hasPk) {
            findings.add(makeFinding("DDL_MISSING_PRIMARY_KEY", "建表缺少主键", "DDL_SPEC", "BLOCK", idx,
                    snippet(stmtSql), "表 `" + tableName + "` 未定义 PRIMARY KEY，会导致聚簇索引退化、主从复制延迟及行级回滚不可用。",
                    "请为表定义自增或雪花 BIGINT 主键（PRIMARY KEY）。"));
        }
        if (ct.getComment() == null || stripQuotes(ct.getComment().toString()).isBlank()) {
            findings.add(makeFinding("DDL_MISSING_TABLE_COMMENT", "建表缺少表注释", "DDL_SPEC", "WARN", idx,
                    snippet(stmtSql), "表 `" + tableName + "` 未填写 COMMENT 业务说明。",
                    "请在建表语句末尾补充 COMMENT='业务含义'。"));
        }
        if (!noCommentCols.isEmpty()) {
            findings.add(makeFinding("DDL_MISSING_COLUMN_COMMENT", "部分字段缺少注释", "DDL_SPEC", "INFO", idx,
                    snippet(stmtSql), "表 `" + tableName + "` 存在缺少 COMMENT 的字段：" + previewList(noCommentCols, 5),
                    "建议为所有业务字段补充清晰的中文 COMMENT 注释。"));
        }
        if (hasFk) {
            findings.add(makeFinding("DDL_FOREIGN_KEY_FORBIDDEN", "不建议使用物理外键", "DDL_SPEC", "WARN", idx,
                    snippet(stmtSql), "表 `" + tableName + "` 定义了物理外键（FOREIGN KEY），会放大写锁竞争并阻碍后续分库分表。",
                    "建议在应用层维护关联完整性，并用普通索引替代外键约束。"));
        }
        if (!floatCols.isEmpty()) {
            findings.add(makeFinding("DDL_FLOAT_DOUBLE_PRECISION", "浮点类型存在精度损失", "DDL_SPEC", "WARN", idx,
                    snippet(stmtSql), "检测到 FLOAT/DOUBLE 字段：" + previewList(floatCols, 5),
                    "金额、费率等精确数值请改用 DECIMAL(M,D)。"));
        }
        if (secondaryIndexes > 6) {
            findings.add(makeFinding("INDEX_TOO_MANY_INDEXES", "单表二级索引过多", "INDEX_ADVICE", "WARN", idx,
                    snippet(stmtSql), "表 `" + tableName + "` 定义了 " + secondaryIndexes + " 个二级索引，会明显拖慢写入性能。",
                    "建议合并最左前缀冗余索引，单表二级索引控制在 6 个以内。"));
        }
        if (!badIndexes.isEmpty()) {
            findings.add(makeFinding("INDEX_NAMING_SPEC", "索引命名不规范", "INDEX_ADVICE", "INFO", idx,
                    snippet(stmtSql), "以下索引命名未遵循规范：" + previewList(badIndexes, 5),
                    "普通索引请使用 idx_ 前缀，唯一索引请使用 uk_ 前缀。"));
        }
        if ("mysql".equalsIgnoreCase(dialect) || "tidb".equalsIgnoreCase(dialect) || "oceanbase".equalsIgnoreCase(dialect)) {
            Matcher mCs = Pattern.compile("(?i)\\b(?:DEFAULT\\s+)?(?:CHARSET|CHARACTER\\s+SET)\\s*=?\\s*['`\"]?([a-zA-Z0-9_]+)").matcher(stmtSql);
            String cs = mCs.find() ? mCs.group(1) : "";
            if (!cs.isEmpty() && !"utf8mb4".equalsIgnoreCase(cs)) {
                findings.add(makeFinding("DDL_NON_UTF8MB4_CHARSET", "字符集非 utf8mb4", "DDL_SPEC", "WARN", idx,
                        snippet(stmtSql), "表 `" + tableName + "` 指定字符集为 `" + cs + "`，可能无法完整存储四字节字符。",
                        "建议统一使用 DEFAULT CHARSET=utf8mb4。"));
            }
        }
    }

    private static void inspectAlterOrIndex(SQLStatement stmt, String stmtSql, int idx, List<Map<String, Object>> findings) {
        String upper = stmtSql.toUpperCase(Locale.ROOT);
        boolean declaresOnline = upper.contains("ALGORITHM=INPLACE") || upper.contains("ALGORITHM=INSTANT") || upper.contains("LOCK=NONE");
        if (PAT_ALTER_DROP_COL.matcher(stmtSql).find()) {
            findings.add(makeFinding("LOCK_ALTER_DROP_COLUMN", "ALTER 删除列存在锁表与兼容风险", "LOCK_RISK", "WARN", idx,
                    snippet(stmtSql), "ALTER TABLE DROP COLUMN 可能触发表重建锁表，且易导致灰度中的旧代码报错。",
                    "请先确认全部服务已下线该列引用，大表请开启在线无锁变更执行。"));
        }
        if (PAT_ALTER_MODIFY_COL.matcher(stmtSql).find() && !declaresOnline) {
            findings.add(makeFinding("LOCK_ALTER_MODIFY_COLUMN", "ALTER 修改列类型/属性存在锁表风险", "LOCK_RISK", "WARN", idx,
                    snippet(stmtSql), "MODIFY/CHANGE COLUMN 在跨类型或缩容时会触发 COPY 重建整表并阻塞写入。",
                    "请先评估表体积与磁盘 2.2 倍余量，大表建议采用在线无锁 DDL 或显式指定 ALGORITHM=INPLACE, LOCK=NONE。"));
        }
        if (PAT_ALTER_ADD_INDEX.matcher(stmtSql).find() && !declaresOnline) {
            findings.add(makeFinding("LOCK_ADD_INDEX", "新增索引需关注锁表与 IO 抖动", "INDEX_ADVICE", "WARN", idx,
                    snippet(stmtSql), "大表新增索引未显式声明 ALGORITHM=INPLACE / LOCK=NONE，建议评估并发写阻塞风险。",
                    "大表建索引建议指定 ALGORITHM=INPLACE, LOCK=NONE 或通过在线无锁限流通道执行。"));
        }
        if (upper.contains("FOREIGN KEY")) {
            findings.add(makeFinding("DDL_FOREIGN_KEY_FORBIDDEN", "禁止添加物理外键", "DDL_SPEC", "WARN", idx,
                    snippet(stmtSql), "ALTER TABLE 添加物理外键会全表扫描并持有表级元数据锁。",
                    "请移除 FOREIGN KEY 约束，改用普通索引与业务层校验。"));
        }
        if (stmt instanceof SQLCreateIndexStatement ci) {
            String idxName = ci.getName() != null ? stripQuotes(ci.getName().getSimpleName()) : "";
            boolean isUnique = ci.getType() != null && ci.getType().toUpperCase(Locale.ROOT).contains("UNIQUE");
            String requiredPrefix = isUnique ? "uk_" : "idx_";
            if (!idxName.isEmpty() && !idxName.toLowerCase(Locale.ROOT).startsWith(requiredPrefix)) {
                findings.add(makeFinding("INDEX_NAMING_SPEC", "索引命名不规范", "INDEX_ADVICE", "INFO", idx,
                        snippet(stmtSql), "索引 `" + idxName + "` 未以 `" + requiredPrefix + "` 开头。",
                        "建议调整为 `" + requiredPrefix + "...` 命名规范。"));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void mergeEngineViolations(Map<String, Object> report,
                                              List<SqlAuditRuleEngine.RuleViolation> violations,
                                              String dialect, String env) {
        List<Map<String, Object>> findings = new ArrayList<>((List<Map<String, Object>>) report.get("findings"));
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> f : findings) {
            seen.add(f.get("statementIndex") + ":" + f.get("ruleCode"));
        }
        for (SqlAuditRuleEngine.RuleViolation v : violations) {
            String key = v.getStatementIndex() + ":" + v.getRuleCode();
            if (seen.contains(key)) continue;
            seen.add(key);
            findings.add(makeFinding(
                    v.getRuleCode(),
                    v.getRuleName(),
                    v.getCategory() != null ? v.getCategory() : "RULE",
                    v.getSeverity() != null ? v.getSeverity() : "WARN",
                    v.getStatementIndex(),
                    v.getSqlSnippet(),
                    v.getMessage(),
                    v.getFixSuggestion() != null ? v.getFixSuggestion() : "请根据团队审核规则修正该语句。"
            ));
        }
        int stmtCount = ((Number) report.getOrDefault("statementCount", 1)).intValue();
        Map<String, Object> rebuilt = buildReviewResult(findings, stmtCount, dialect, env);
        report.clear();
        report.putAll(rebuilt);
    }

    private static Map<String, Object> buildReviewResult(List<Map<String, Object>> findings,
                                                         int statementCount,
                                                         String dialect,
                                                         String env) {
        int blocking = 0;
        int warning = 0;
        int info = 0;
        for (Map<String, Object> f : findings) {
            String sev = String.valueOf(f.getOrDefault("severity", "INFO")).toUpperCase(Locale.ROOT);
            if ("BLOCK".equals(sev)) blocking++;
            else if ("WARN".equals(sev)) warning++;
            else info++;
        }
        int score = Math.max(0, Math.min(100, 100 - blocking * 25 - warning * 10 - info * 3));
        boolean passed = blocking == 0;
        String conclusion = passed ? "passed" : "blocked";
        String markdown = buildMarkdownSummary(passed, score, statementCount, blocking, warning, info, dialect, env, findings);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("passed", passed);
        out.put("conclusion", conclusion);
        out.put("score", score);
        out.put("blockingCount", blocking);
        out.put("warningCount", warning);
        out.put("infoCount", info);
        out.put("statementCount", statementCount);
        out.put("dialect", dialect);
        out.put("env", env);
        out.put("findings", findings);
        out.put("markdownSummary", markdown);
        return out;
    }

    private static String buildMarkdownSummary(boolean passed, int score, int statementCount,
                                               int blocking, int warning, int info,
                                               String dialect, String env,
                                               List<Map<String, Object>> findings) {
        StringBuilder sb = new StringBuilder();
        sb.append("### ").append(passed ? "✅" : "❌").append(" 稳骥 Pacer SQL 自动审核评审报告\n\n");
        sb.append("- **审核结论**：`").append(passed ? "passed" : "blocked").append("`（")
                .append(passed ? "通过门禁" : "存在阻断级风险，已拦截").append("）\n");
        sb.append("- **综合评分**：**").append(score).append(" / 100** | **方言 / 环境**：`")
                .append(dialect).append("` / `").append(env).append("`\n");
        sb.append("- **检测统计**：语句 `").append(statementCount).append("` 条 · 阻断 `").append(blocking)
                .append("` 项 · 警告 `").append(warning).append("` 项 · 建议 `").append(info).append("` 项\n\n");

        if (findings.isEmpty()) {
            sb.append("> 未发现高危锁表、无条件删改或规范违规项，符合上线准入标准。\n");
        } else {
            sb.append("| 语句# | 级别 | 维度 | 规则 | 风险说明 | 优化与修复建议 |\n");
            sb.append("|---:|---|---|---|---|---|\n");
            for (Map<String, Object> f : findings) {
                String sev = String.valueOf(f.getOrDefault("severity", "INFO"));
                String badge = "BLOCK".equals(sev) ? "🔴 BLOCK" : ("WARN".equals(sev) ? "🟠 WARN" : "🔵 INFO");
                sb.append("| ").append(f.getOrDefault("statementIndex", 1))
                        .append(" | ").append(badge)
                        .append(" | ").append(escapeMdCell(String.valueOf(f.getOrDefault("category", ""))))
                        .append(" | ").append(escapeMdCell(String.valueOf(f.getOrDefault("ruleName", ""))))
                        .append(" | ").append(escapeMdCell(String.valueOf(f.getOrDefault("message", ""))))
                        .append(" | ").append(escapeMdCell(String.valueOf(f.getOrDefault("suggestion", ""))))
                        .append(" |\n");
            }
        }
        return sb.toString();
    }

    private static Map<String, Object> makeFinding(String ruleCode, String ruleName, String category,
                                                   String severity, int stmtIdx, String sqlSnippet,
                                                   String message, String suggestion) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ruleCode", ruleCode);
        m.put("ruleName", ruleName);
        m.put("category", category);
        m.put("severity", severity);
        m.put("statementIndex", stmtIdx);
        m.put("sqlSnippet", sqlSnippet);
        m.put("message", message);
        m.put("suggestion", suggestion);
        return m;
    }

    public static boolean verifyGitHubSignature(String secret, String rawBody, String signatureHeader) {
        if (secret == null || secret.isEmpty() || signatureHeader == null || !signatureHeader.startsWith("sha256=")) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal((rawBody != null ? rawBody : "").getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder("sha256=");
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return constantTimeEquals(hex.toString(), signatureHeader.trim());
        } catch (Exception e) {
            return false;
        }
    }

    public static String extractSqlFromPayload(JsonNode payload, String markdownBody) {
        return extractSqlFromPayload(payload, markdownBody, ".*\\.sql$");
    }

    public static String extractSqlFromPayload(JsonNode payload, String markdownBody, String sqlPathPattern) {
        Pattern pathPattern = compileSafePathPattern(sqlPathPattern);
        if (payload != null) {
            String direct = payload.path("sql_content").asText("").trim();
            if (!direct.isEmpty()) return direct;

            if (payload.has("sql_files") && payload.get("sql_files").isArray()) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode f : payload.get("sql_files")) {
                    String c = f.path("content").asText("").trim();
                    if (!c.isEmpty()) {
                        sb.append("-- File: ").append(f.path("path").asText("migration.sql")).append("\n").append(c).append("\n");
                    }
                }
                if (sb.length() > 0) return sb.toString().trim();
            }

            // GitHub PR files / GitLab MR changes（支持 content 或 unified diff patch/diff 提取新增行）
            for (String arrField : new String[]{"files", "changes"}) {
                if (payload.has(arrField) && payload.get(arrField).isArray()) {
                    StringBuilder sb = new StringBuilder();
                    for (JsonNode f : payload.get(arrField)) {
                        String path = f.path("filename").asText(f.path("new_path").asText(f.path("path").asText("")));
                        if (!path.isEmpty() && !pathPattern.matcher(path).matches()) {
                            continue;
                        }
                        String content = f.path("content").asText("").trim();
                        if (content.isEmpty()) {
                            String patch = f.path("patch").asText(f.path("diff").asText(""));
                            content = extractAddedLinesFromDiff(patch);
                        }
                        if (!content.isEmpty()) {
                            sb.append("-- File: ").append(path.isEmpty() ? "migration.sql" : path)
                                    .append("\n").append(content).append("\n");
                        }
                    }
                    if (sb.length() > 0) return sb.toString().trim();
                }
            }
        }
        if (markdownBody != null && !markdownBody.isBlank()) {
            Matcher m = SQL_CODE_BLOCK.matcher(markdownBody);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String block = m.group(1).trim();
                if (!block.isEmpty()) {
                    sb.append(block).append("\n");
                }
            }
            if (sb.length() > 0) return sb.toString().trim();
        }
        return "";
    }

    private static String extractAddedLinesFromDiff(String diff) {
        if (diff == null || diff.isBlank()) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : diff.split("\\r?\\n")) {
            if (line.startsWith("+++") || line.startsWith("@@") || line.startsWith("---")) {
                continue;
            }
            if (line.startsWith("+")) {
                sb.append(line.substring(1)).append('\n');
            }
        }
        return sb.toString().trim();
    }

    private static Pattern compileSafePathPattern(String raw) {
        if (raw == null || raw.isBlank()) {
            return Pattern.compile(".*\\.sql$", Pattern.CASE_INSENSITIVE);
        }
        try {
            return Pattern.compile(raw.trim(), Pattern.CASE_INSENSITIVE);
        } catch (Exception ignored) {
            return Pattern.compile(".*\\.sql$", Pattern.CASE_INSENSITIVE);
        }
    }

    private Map<String, Object> reviewSubmitAndWriteBack(GitOpsWebhookConfig cfg, String providerLabel,
                                                         String prOrMrId, String commitSha,
                                                         String title, String sql) {
        String prevTenant = TenantContextHolder.getTenantId();
        TenantContextHolder.setTenantId(normTenant(cfg.getTenantId()));
        try {
            String dialect = "mysql";
            String env = "PROD";
            if (dbInstanceMapper != null && cfg.getInstanceId() != null) {
                DbInstance inst = dbInstanceMapper.selectById(cfg.getInstanceId());
                if (inst != null) {
                    if (inst.getDbType() != null && !inst.getDbType().isBlank()) dialect = inst.getDbType();
                    if (inst.getEnv() != null && !inst.getEnv().isBlank()) env = inst.getEnv();
                }
            }

            Map<String, Object> review = reviewSql(sql, dialect, env);
            boolean passed = Boolean.TRUE.equals(review.get("passed"));
            int score = ((Number) review.getOrDefault("score", 0)).intValue();
            int blockingCount = ((Number) review.getOrDefault("blockingCount", 0)).intValue();
            int warningCount = ((Number) review.getOrDefault("warningCount", 0)).intValue();
            String markdownSummary = String.valueOf(review.getOrDefault("markdownSummary", ""));

            Long ticketId = null;
            String status;
            StringBuilder commentSb = new StringBuilder(markdownSummary);
            commentSb.append("\n---\n");
            commentSb.append("- 目标库：`").append(cfg.getDbName()).append("`（实例 #").append(cfg.getInstanceId()).append("）\n");

            if (!passed) {
                status = "BLOCKED_BY_REVIEW";
            } else {
                String reason = "[GitOps/" + providerLabel + " " + cfg.getRepoFullName()
                        + (prOrMrId != null && !prOrMrId.isEmpty() ? " #" + prOrMrId : "") + "] " + title;
                try {
                    SqlTicket ticket = ticketService.submitTicket(
                            cfg.getSubmitterUsername(),
                            cfg.getInstanceId(),
                            cfg.getDbName(),
                            "SQL_AUDIT",
                            reason,
                            sql,
                            null,
                            null,
                            null,
                            null
                    );
                    ticketId = ticket.getId();
                    status = ticket.getStatus();
                    cfg.setLastEventAt(new Date());
                    cfg.setLastTicketId(ticketId);
                    configMapper.updateById(cfg);
                    commentSb.append("- 已自动创建变更工单：`#").append(ticketId).append("`（状态：`").append(status).append("`）\n");
                } catch (Exception e) {
                    passed = false;
                    status = "REJECTED_BY_AUDIT";
                    review.put("passed", false);
                    review.put("conclusion", "blocked");
                    commentSb.append("- **工单门禁拦截原因**：").append(e.getMessage()).append("\n");
                }
            }

            String finalComment = commentSb.toString();
            boolean commentWrittenBack = postCommentIfConfigured(cfg, prOrMrId, finalComment);
            boolean commitStatusWrittenBack = postCommitStatusIfConfigured(cfg, commitSha, passed, score, blockingCount, warningCount);

            Map<String, Object> res = new LinkedHashMap<>(review);
            res.put("accepted", true);
            res.put("auditPassed", passed);
            res.put("ticketId", ticketId);
            res.put("status", status);
            res.put("commentWrittenBack", commentWrittenBack);
            res.put("commitStatusWrittenBack", commitStatusWrittenBack);
            return res;
        } finally {
            if (prevTenant != null) TenantContextHolder.setTenantId(prevTenant);
            else TenantContextHolder.clear();
        }
    }

    boolean postCommentIfConfigured(GitOpsWebhookConfig cfg, String prOrMrId, String commentMarkdown) {
        if (prOrMrId == null || prOrMrId.isBlank()) return false;
        String token = decryptSafe(cfg.getApiTokenCipher());
        if (token.isEmpty()) return false;
        String baseUrl = cfg.getApiBaseUrl() != null ? cfg.getApiBaseUrl().replaceAll("/+$", "") : "";
        if (baseUrl.isEmpty()) return false;

        String url;
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = new HashMap<>();
        if ("GITHUB".equalsIgnoreCase(cfg.getProvider())) {
            headers.setBearerAuth(token);
            headers.set("Accept", "application/vnd.github+json");
            url = baseUrl + "/repos/" + cfg.getRepoFullName() + "/issues/" + prOrMrId + "/comments";
            body.put("body", commentMarkdown);
        } else {
            headers.set("PRIVATE-TOKEN", token);
            String encodedProject = URLEncoder.encode(cfg.getRepoFullName(), StandardCharsets.UTF_8);
            url = baseUrl + "/projects/" + encodedProject + "/merge_requests/" + prOrMrId + "/notes";
            body.put("body", commentMarkdown);
        }

        String ssrfErr = outboundUrlValidator.validate(url, false);
        if (ssrfErr != null) {
            log.warn("GitOps 回写评论地址被 SSRF 拦截: {}", ssrfErr);
            return false;
        }
        try {
            restTemplate.postForEntity(url, new HttpEntity<>(body, headers), String.class);
            return true;
        } catch (Exception e) {
            log.warn("GitOps 回写 PR/MR 评论失败 ({} #{}): {}", cfg.getRepoFullName(), prOrMrId, e.getMessage());
            return false;
        }
    }

    boolean postCommitStatusIfConfigured(GitOpsWebhookConfig cfg, String commitSha,
                                         boolean passed, int score, int blockingCount, int warningCount) {
        if (commitSha == null || commitSha.isBlank() || !commitSha.trim().matches("^[a-fA-F0-9]{7,64}$")) {
            return false;
        }
        String token = decryptSafe(cfg.getApiTokenCipher());
        if (token.isEmpty()) return false;
        String baseUrl = cfg.getApiBaseUrl() != null ? cfg.getApiBaseUrl().replaceAll("/+$", "") : "";
        if (baseUrl.isEmpty()) return false;

        String sha = commitSha.trim();
        String description = passed
                ? "Pacer SQL 审核通过（评分 " + score + "/100，警告 " + warningCount + " 项）"
                : "Pacer SQL 审核阻断（评分 " + score + "/100，阻断 " + blockingCount + " 项）";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = new LinkedHashMap<>();
        String url;
        if ("GITHUB".equalsIgnoreCase(cfg.getProvider())) {
            headers.setBearerAuth(token);
            headers.set("Accept", "application/vnd.github+json");
            url = baseUrl + "/repos/" + cfg.getRepoFullName() + "/statuses/" + sha;
            body.put("state", passed ? "success" : "failure");
            body.put("context", "pacer/sql-review");
            body.put("description", description);
        } else {
            headers.set("PRIVATE-TOKEN", token);
            String encodedProject = URLEncoder.encode(cfg.getRepoFullName(), StandardCharsets.UTF_8);
            url = baseUrl + "/projects/" + encodedProject + "/statuses/" + sha;
            body.put("state", passed ? "success" : "failed");
            body.put("name", "pacer/sql-review");
            body.put("description", description);
        }

        String ssrfErr = outboundUrlValidator.validate(url, false);
        if (ssrfErr != null) {
            log.warn("GitOps 回写 Commit Status 地址被 SSRF 拦截: {}", ssrfErr);
            return false;
        }
        try {
            restTemplate.postForEntity(url, new HttpEntity<>(body, headers), String.class);
            return true;
        } catch (Exception e) {
            log.warn("GitOps 回写 Commit Status 失败 ({} @{}): {}", cfg.getRepoFullName(), sha, e.getMessage());
            return false;
        }
    }

    private GitOpsWebhookConfig findMatchingConfig(String provider, String repoFullName) {
        GitOpsWebhookConfig cfg = configMapper.selectOne(new QueryWrapper<GitOpsWebhookConfig>()
                .eq("provider", provider)
                .eq("repo_full_name", repoFullName)
                .eq("enabled", true)
                .last("LIMIT 1"));
        if (cfg == null) {
            throw new BusinessException("A0404", "未找到已启用的 " + provider + " GitOps 仓库配置：" + repoFullName);
        }
        return cfg;
    }

    private JsonNode parseJson(String rawBody) {
        try {
            return objectMapper.readTree(rawBody != null ? rawBody : "{}");
        } catch (Exception e) {
            throw new BusinessException("A0400", "Webhook 请求体 JSON 格式无效");
        }
    }

    private String decryptSafe(String cipher) {
        if (cipher == null || cipher.isBlank()) return "";
        return dbCredentialCrypto.isEncryptedFormat(cipher) ? dbCredentialCrypto.decrypt(cipher) : cipher;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isAlwaysTrueExpr(SQLExpr where, String stmtSql) {
        if (where instanceof SQLBooleanExpr boolExpr && Boolean.TRUE.equals(boolExpr.getBooleanValue())) {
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
                if (isAlwaysTrueExpr(bin.getLeft(), "") || isAlwaysTrueExpr(bin.getRight(), "")) {
                    return true;
                }
            }
        }
        return stmtSql != null && !stmtSql.isEmpty() && PAT_WHERE_ALWAYS_TRUE.matcher(stmtSql).find();
    }

    private Map<String, Object> toSafeView(GitOpsWebhookConfig c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        m.put("name", c.getName());
        m.put("provider", c.getProvider());
        m.put("repoFullName", c.getRepoFullName());
        m.put("targetBranch", c.getTargetBranch());
        m.put("apiBaseUrl", c.getApiBaseUrl());
        m.put("instanceId", c.getInstanceId());
        m.put("dbName", c.getDbName());
        m.put("sqlPathPattern", c.getSqlPathPattern());
        m.put("submitterUsername", c.getSubmitterUsername());
        m.put("enabled", c.getEnabled());
        m.put("hasSecret", c.getSecretCipher() != null && !c.getSecretCipher().isBlank());
        m.put("hasApiToken", c.getApiTokenCipher() != null && !c.getApiTokenCipher().isBlank());
        m.put("autoReviewEnabled", true);
        m.put("writeCommitStatus", true);
        m.put("lastEventAt", c.getLastEventAt());
        m.put("lastTicketId", c.getLastTicketId());
        m.put("createdAt", c.getCreatedAt());
        return m;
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

    private static String previewList(List<String> items, int limit) {
        if (items.size() <= limit) return String.join("、", items);
        return String.join("、", items.subList(0, limit)) + " 等 " + items.size() + " 项";
    }

    private static String snippet(String sql) {
        if (sql == null) return "";
        String s = sql.replaceAll("\\s+", " ").trim();
        return s.length() > 140 ? s.substring(0, 137) + "..." : s;
    }

    private static String sanitizeSingleLine(String msg) {
        if (msg == null || msg.isBlank()) return "未知语法错误";
        String clean = msg.replaceAll("[\\r\\n]+", " ").trim();
        return clean.length() > 180 ? clean.substring(0, 177) + "..." : clean;
    }

    private static String escapeMdCell(String s) {
        if (s == null) return "";
        return s.replace("|", "\\|").replace("\r", " ").replace("\n", " ").trim();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String currentTenant() {
        String tid = TenantContextHolder.getTenantId();
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }

    private static String normTenant(String tid) {
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }
}
