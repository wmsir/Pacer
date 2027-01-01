package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SysUser;
import com.wmdb.security.AiSqlSanitizer;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI DBA Agent 自主根因分析（RCA）诊断服务
 * <p>
 * 采用严格的只读工具调用链路（Tool-Calling RCA Loop）：
 * <ol>
 *   <li>前置安全清洗与只读校验（{@link AiSqlSanitizer} 字面量与敏感凭据脱敏 + 严禁执行任何写操作）；</li>
 *   <li>采集慢查询指纹 Top 排行（{@link SlowQueryService#analyzeSlowQueries}）；</li>
 *   <li>采集实时锁等待阻塞树与死锁环路（{@link EnterprisePowerOpsService#analyzeBlockingTree}）；</li>
 *   <li>探测表结构与索引元数据并生成最左前缀索引建议（{@link SlowQueryService#recommendIndexes}）；</li>
 *   <li>对只读 SQL 执行安全 {@code EXPLAIN} 执行计划探查（严禁 {@code EXPLAIN ANALYZE}）；</li>
 *   <li>确定性根因规则推理 + 安全 SQL 改写 + 可选大模型综合研判。</li>
 * </ol>
 * </p>
 */
@Slf4j
@Service
public class AiAgentService {

    private static final int EXPLAIN_TIMEOUT_SEC = 8;
    private static final int MAX_EXPLAIN_ROWS = 50;

    private static final Pattern YEAR_EQ_PATTERN = Pattern.compile(
            "(?i)\\bYEAR\\s*\\(\\s*([`\"]?[A-Za-z0-9_.$]+[`\"]?)\\s*\\)\\s*=\\s*(\\d{4})\\b");
    private static final Pattern LEADING_WILDCARD_PATTERN = Pattern.compile(
            "(?i)\\bLIKE\\s+'%[^']*'");
    private static final Pattern DEEP_LIMIT_PATTERN = Pattern.compile(
            "(?i)\\bLIMIT\\s+(\\d+)\\s*,\\s*(\\d+)\\b");
    private static final Pattern OFFSET_LIMIT_PATTERN = Pattern.compile(
            "(?i)\\bLIMIT\\s+(\\d+)\\s+OFFSET\\s+(\\d+)\\b");
    private static final Pattern EMBEDDED_SQL_PATTERN = Pattern.compile(
            "(?is)\\b((?:WITH\\s+[A-Za-z0-9_]+\\s+AS\\s*\\(|SELECT\\s+).+?)(?:;|$)");
    private static final Pattern FUNC_ON_COL_WHERE_PATTERN = Pattern.compile(
            "(?i)\\bWHERE\\b[^;]*\\b(DATE|YEAR|MONTH|SUBSTR|SUBSTRING|LOWER|UPPER|COALESCE|IFNULL|CAST|CONVERT)\\s*\\(\\s*([`\"]?[A-Za-z0-9_.$]+[`\"]?)");

    @Autowired(required = false)
    private DbInstanceService dbInstanceService;

    @Autowired(required = false)
    private TargetDataSourceManager targetDataSourceManager;

    @Autowired(required = false)
    private SlowQueryService slowQueryService;

    @Autowired(required = false)
    private EnterprisePowerOpsService enterprisePowerOpsService;

    @Autowired(required = false)
    private AiSchemaContextService aiSchemaContextService;

    @Autowired(required = false)
    private AiService aiService;

    @Value("${wmdb.ai.sanitize-sql-literals:true}")
    private boolean sanitizeSqlLiterals = true;

    public AiAgentService() {
    }

    public AiAgentService(DbInstanceService dbInstanceService,
                          TargetDataSourceManager targetDataSourceManager,
                          SlowQueryService slowQueryService,
                          EnterprisePowerOpsService enterprisePowerOpsService,
                          AiSchemaContextService aiSchemaContextService,
                          AiService aiService) {
        this.dbInstanceService = dbInstanceService;
        this.targetDataSourceManager = targetDataSourceManager;
        this.slowQueryService = slowQueryService;
        this.enterprisePowerOpsService = enterprisePowerOpsService;
        this.aiSchemaContextService = aiSchemaContextService;
        this.aiService = aiService;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DiagnoseRequest {
        private Long instanceId;
        private String dbName;
        private String sql;
        private String question;
        private Boolean includeLlmSynthesis;
        private Integer slowQueryLimit;
    }

    /**
     * 兼容旧版指令入口：运行只读静态 RCA 分析并返回结构化中文排障摘要。
     */
    public String interactWithAgent(String instruction) {
        String safeInstr = instruction != null ? instruction.trim() : "";
        log.info("AI DBA Agent received instruction, length={}", safeInstr.length());
        if (safeInstr.isEmpty()) {
            return "请提供待诊断的 SQL 语句或数据库异常现象描述，AI DBA Agent 将自动执行根因分析并输出索引与改写建议。";
        }
        String extractedSql = extractEmbeddedSql(safeInstr);
        Map<String, Object> report = diagnose(null, DiagnoseRequest.builder()
                .sql(extractedSql)
                .question(safeInstr)
                .includeLlmSynthesis(true)
                .build());
        return formatReadableSummary(report);
    }

    /**
     * 完整只读工具调用根因诊断主循环（POST /api/v1/ai/agent/diagnose）。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> diagnose(SysUser user, DiagnoseRequest req) {
        long startMs = System.currentTimeMillis();
        if (req == null) {
            throw new BusinessException("A0400", "AI 诊断请求参数不能为空");
        }
        String rawSql = req.getSql() != null ? req.getSql().trim() : "";
        String rawQuestion = req.getQuestion() != null ? req.getQuestion().trim() : "";
        if (rawSql.isEmpty() && rawQuestion.isEmpty() && req.getInstanceId() == null) {
            throw new BusinessException("A0400", "请至少提供目标实例 ID、待诊断 SQL 或排障问题描述");
        }
        if (rawSql.isEmpty() && !rawQuestion.isEmpty()) {
            rawSql = extractEmbeddedSql(rawQuestion);
        }

        DbInstance instance = null;
        String dbType = "mysql";
        String dbName = req.getDbName() != null ? req.getDbName().trim() : "";
        if (req.getInstanceId() != null && dbInstanceService != null) {
            instance = dbInstanceService.requireInstanceAccess(req.getInstanceId(), user);
            dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
            if (dbName.isEmpty() && instance.getDatabaseName() != null) {
                dbName = instance.getDatabaseName().trim();
            }
        }

        List<Map<String, Object>> evidenceChain = new ArrayList<>();
        int stepSeq = 1;

        // =====================================================================
        // Tool 1: 安全脱敏与只读边界门禁（AiSqlSanitizer）
        // =====================================================================
        long t1 = System.currentTimeMillis();
        String sanitizedSql = rawSql.isEmpty() ? "" : (sanitizeSqlLiterals ? AiSqlSanitizer.sanitizeSqlForLlm(rawSql, dbType) : rawSql);
        String scrubbedQuestion = rawQuestion.isEmpty() ? "" : (sanitizeSqlLiterals ? AiSqlSanitizer.scrubFreeTextForLlm(rawQuestion) : rawQuestion);

        boolean sqlProvided = !rawSql.isEmpty();
        boolean readOnlySqlVerified = false;
        String readOnlyCheckNote = "未提供待探查 SQL";
        if (sqlProvided) {
            try {
                SqlQueryService.validateReadOnlySql(rawSql, false, dbType);
                readOnlySqlVerified = true;
                readOnlyCheckNote = "已通过只读语法树门禁，允许执行无副作用 EXPLAIN 探查";
            } catch (Exception ex) {
                readOnlySqlVerified = false;
                readOnlyCheckNote = "检测到非只读语句或复杂脚本，已强制禁止实时 EXPLAIN，仅执行离线静态规则诊断";
            }
        }

        Map<String, Object> safetyChecks = new LinkedHashMap<>();
        safetyChecks.put("readOnlyToolsOnly", true);
        safetyChecks.put("explainAnalyzeBlocked", true);
        safetyChecks.put("sqlReadOnlyVerified", readOnlySqlVerified);
        safetyChecks.put("sqlLiteralsScrubbed", sanitizeSqlLiterals && sqlProvided);
        safetyChecks.put("questionPiiScrubbed", sanitizeSqlLiterals && !rawQuestion.isEmpty());
        safetyChecks.put("outboundSanitizer", "AiSqlSanitizer");
        safetyChecks.put("note", readOnlyCheckNote);

        evidenceChain.add(buildEvidenceStep(stepSeq++, "sql_safety_sanitizer", "OK",
                System.currentTimeMillis() - t1,
                readOnlyCheckNote + (sanitizeSqlLiterals ? "；敏感字面量与凭据已清洗" : ""),
                Map.of("sqlReadOnlyVerified", readOnlySqlVerified, "sanitizedSql", sanitizedSql)));

        // =====================================================================
        // Tool 2: Top 慢查询采集（SlowQueryService）
        // =====================================================================
        Map<String, Object> slowQueryData = null;
        if (instance != null && slowQueryService != null) {
            long t2 = System.currentTimeMillis();
            int slowLimit = req.getSlowQueryLimit() != null ? Math.max(3, Math.min(req.getSlowQueryLimit(), 30)) : 10;
            try {
                slowQueryData = slowQueryService.analyzeSlowQueries(user, instance.getId(), dbName, slowLimit, 0L);
                int digestCnt = ((Number) slowQueryData.getOrDefault("digestCount", 0)).intValue();
                long fullScans = ((Number) slowQueryData.getOrDefault("fullScanCount", 0L)).longValue();
                evidenceChain.add(buildEvidenceStep(stepSeq++, "slow_query_collector", "OK",
                        System.currentTimeMillis() - t2,
                        String.format("采集到 %d 条慢查询指纹（来源：%s），其中 %d 条存在全表扫描",
                                digestCnt, slowQueryData.getOrDefault("source", "UNKNOWN"), fullScans),
                        Map.of("source", slowQueryData.getOrDefault("source", ""),
                                "digestCount", digestCnt,
                                "fullScanCount", fullScans,
                                "topItems", summarizeSlowItems((List<Map<String, Object>>) slowQueryData.get("items")))));
            } catch (Exception ex) {
                evidenceChain.add(buildEvidenceStep(stepSeq++, "slow_query_collector", "DEGRADED",
                        System.currentTimeMillis() - t2,
                        "慢查询采集降级跳过：" + safeMsg(ex),
                        Collections.emptyMap()));
            }
        }

        // =====================================================================
        // Tool 3: 实时锁等待阻塞树与死锁环路采集（EnterprisePowerOpsService）
        // =====================================================================
        Map<String, Object> blockingTreeData = null;
        if (instance != null && enterprisePowerOpsService != null) {
            long t3 = System.currentTimeMillis();
            try {
                blockingTreeData = enterprisePowerOpsService.analyzeBlockingTree(user, instance.getId(), true);
                int rootCount = ((Number) blockingTreeData.getOrDefault("rootBlockerCount", 0)).intValue();
                int blockedCount = ((Number) blockingTreeData.getOrDefault("totalBlockedSessions", 0)).intValue();
                List<?> deadlocks = blockingTreeData.get("deadlocks") instanceof List<?> dl ? dl : Collections.emptyList();
                evidenceChain.add(buildEvidenceStep(stepSeq++, "lock_blocking_tree_inspector", "OK",
                        System.currentTimeMillis() - t3,
                        String.format("锁拓扑检测：源头阻塞会话 %d 个，受阻塞会话 %d 个，近期死锁记录 %d 条",
                                rootCount, blockedCount, deadlocks.size()),
                        Map.of("rootBlockerCount", rootCount,
                                "totalBlockedSessions", blockedCount,
                                "deadlockCount", deadlocks.size(),
                                "probeStatus", blockingTreeData.getOrDefault("probeStatus", "UNKNOWN"))));
            } catch (Exception ex) {
                evidenceChain.add(buildEvidenceStep(stepSeq++, "lock_blocking_tree_inspector", "DEGRADED",
                        System.currentTimeMillis() - t3,
                        "锁阻塞树采集降级跳过：" + safeMsg(ex),
                        Collections.emptyMap()));
            }
        }

        // =====================================================================
        // Tool 4: 表/索引元数据与最左前缀索引分析（SlowQueryService + SchemaContext）
        // =====================================================================
        Map<String, Object> indexReport = null;
        String schemaContext = "";
        if (sqlProvided) {
            long t4 = System.currentTimeMillis();
            try {
                if (instance != null && slowQueryService != null) {
                    indexReport = slowQueryService.recommendIndexes(user, instance.getId(), dbName, rawSql);
                } else {
                    indexReport = SlowQueryService.analyzeIndexRecommendations(rawSql, dbType, dbName, Collections.emptyMap());
                }
                List<?> recs = indexReport.get("recommendations") instanceof List<?> l ? l : Collections.emptyList();
                List<?> warns = indexReport.get("warnings") instanceof List<?> l ? l : Collections.emptyList();
                evidenceChain.add(buildEvidenceStep(stepSeq++, "schema_and_index_inspector", "OK",
                        System.currentTimeMillis() - t4,
                        String.format("表结构与索引分析完成（模式：%s）：生成 %d 条索引建议，%d 条语法反模式提示",
                                indexReport.getOrDefault("metadataSource", "STATIC_AST"), recs.size(), warns.size()),
                        Map.of("metadataSource", indexReport.getOrDefault("metadataSource", "STATIC_AST"),
                                "recommendationCount", recs.size(),
                                "warningCount", warns.size())));
            } catch (Exception ex) {
                evidenceChain.add(buildEvidenceStep(stepSeq++, "schema_and_index_inspector", "DEGRADED",
                        System.currentTimeMillis() - t4,
                        "索引元数据静态分析跳过：" + safeMsg(ex),
                        Collections.emptyMap()));
            }
        }
        if (instance != null && aiSchemaContextService != null && !dbName.isEmpty() && user != null) {
            try {
                schemaContext = aiSchemaContextService.loadPermittedSchemaContext(user, instance.getId(), dbName, null);
            } catch (Exception ignored) {
            }
        }

        // =====================================================================
        // Tool 5: 只读 EXPLAIN 执行计划探查（严禁 EXPLAIN ANALYZE）
        // =====================================================================
        List<Map<String, Object>> explainRows = Collections.emptyList();
        if (sqlProvided && readOnlySqlVerified && instance != null && targetDataSourceManager != null) {
            long t5 = System.currentTimeMillis();
            try {
                explainRows = probeReadOnlyExplainPlan(instance, dbType, dbName, rawSql);
                evidenceChain.add(buildEvidenceStep(stepSeq++, "explain_plan_analyzer", "OK",
                        System.currentTimeMillis() - t5,
                        "已实时获取只读 EXPLAIN 执行计划（共 " + explainRows.size() + " 步算子）",
                        Map.of("planSteps", explainRows)));
            } catch (Exception ex) {
                evidenceChain.add(buildEvidenceStep(stepSeq++, "explain_plan_analyzer", "STATIC_FALLBACK",
                        System.currentTimeMillis() - t5,
                        "实时 EXPLAIN 不可用，已切换为静态执行路径启发式分析：" + safeMsg(ex),
                        Collections.emptyMap()));
            }
        } else if (sqlProvided) {
            evidenceChain.add(buildEvidenceStep(stepSeq++, "explain_plan_analyzer", "STATIC_FALLBACK",
                    0L,
                    readOnlySqlVerified ? "未绑定在线实例，已采用静态语法树执行计划推演" : "非只读 SQL 已禁止执行实时 EXPLAIN",
                    Collections.emptyMap()));
        }

        // =====================================================================
        // Step 6: 确定性根因推理引擎 + 索引建议汇总 + 确定性 SQL 改写
        // =====================================================================
        Map<String, Object> rcaEval = evaluateDeterministicRca(
                rawSql, scrubbedQuestion, dbType, slowQueryData, blockingTreeData, explainRows, indexReport);

        List<Map<String, Object>> rootCauses = (List<Map<String, Object>>) rcaEval.get("rootCauses");
        List<Map<String, Object>> recommendedIndexes = (List<Map<String, Object>>) rcaEval.get("recommendedIndexes");
        String rewrittenSql = String.valueOf(rcaEval.getOrDefault("rewrittenSql", ""));
        String summary = String.valueOf(rcaEval.getOrDefault("summary", ""));

        // =====================================================================
        // Step 7: 可选大模型综合研判（严格仅传清洗后的脱敏 SQL 与结构化指标）
        // =====================================================================
        String llmSynthesis = null;
        boolean wantLlm = !Boolean.FALSE.equals(req.getIncludeLlmSynthesis());
        if (wantLlm && aiService != null) {
            long t7 = System.currentTimeMillis();
            try {
                String sysPrompt = "你是一位资深数据库根因诊断专家（AI DBA）。请结合以下已经过只读工具链采集并脱敏的诊断证据，给出简洁、准确、可落地的中文综合根因结论与处置优先级建议（切勿编造不存在的表或字段）。";
                StringBuilder userPrompt = new StringBuilder();
                userPrompt.append("数据库引擎：").append(dbType).append("\n");
                if (!scrubbedQuestion.isEmpty()) {
                    userPrompt.append("问题描述（已脱敏）：").append(scrubbedQuestion).append("\n");
                }
                if (!sanitizedSql.isEmpty()) {
                    userPrompt.append("目标 SQL（字面量已清洗）：").append(sanitizedSql).append("\n");
                }
                userPrompt.append("已识别确定性根因数量：").append(rootCauses.size()).append("\n");
                for (Map<String, Object> rc : rootCauses) {
                    userPrompt.append("- [").append(rc.get("severity")).append("] ")
                            .append(rc.get("title")).append("：").append(rc.get("detail")).append("\n");
                }
                if (!recommendedIndexes.isEmpty()) {
                    userPrompt.append("建议索引：\n");
                    for (Map<String, Object> idx : recommendedIndexes) {
                        userPrompt.append("- ").append(idx.getOrDefault("ddl", idx)).append("\n");
                    }
                }
                if (!schemaContext.isBlank()) {
                    userPrompt.append("\n参考表结构上下文：\n")
                            .append(schemaContext.length() > 1500 ? schemaContext.substring(0, 1500) : schemaContext);
                }
                String rawLlm = aiService.callLlm(sysPrompt, userPrompt.toString());
                if (rawLlm != null && !rawLlm.isBlank()
                        && !rawLlm.contains("(AI 提示)")
                        && !rawLlm.contains("未配置真实 API Key")
                        && !rawLlm.startsWith("【AI ")) {
                    llmSynthesis = rawLlm.trim();
                    evidenceChain.add(buildEvidenceStep(stepSeq++, "llm_rca_synthesizer", "OK",
                            System.currentTimeMillis() - t7,
                            "已完成脱敏证据链的大模型综合研判",
                            Map.of("chars", llmSynthesis.length())));
                } else {
                    evidenceChain.add(buildEvidenceStep(stepSeq++, "llm_rca_synthesizer", "SKIPPED",
                            System.currentTimeMillis() - t7,
                            "未配置外部大模型凭据或远端不可用，已完整输出确定性 RCA 根因与索引建议",
                            Collections.emptyMap()));
                }
            } catch (Exception ex) {
                evidenceChain.add(buildEvidenceStep(stepSeq++, "llm_rca_synthesizer", "SKIPPED",
                        System.currentTimeMillis() - t7,
                        "大模型综合研判跳过：" + safeMsg(ex),
                        Collections.emptyMap()));
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("instanceId", req.getInstanceId());
        response.put("instanceName", instance != null ? instance.getName() : null);
        response.put("dbName", dbName);
        response.put("dbType", dbType);
        response.put("summary", summary);
        response.put("sanitizedSql", sanitizedSql);
        response.put("evidenceChain", evidenceChain);
        response.put("rootCauses", rootCauses);
        response.put("recommendedIndexes", recommendedIndexes);
        response.put("rewrittenSql", rewrittenSql);
        response.put("safetyChecks", safetyChecks);
        response.put("explainPlan", explainRows);
        response.put("llmSynthesis", llmSynthesis);
        response.put("diagnosedAt", Instant.now().toString());
        response.put("durationMs", System.currentTimeMillis() - startMs);
        return response;
    }

    /**
     * 纯函数确定性根因规则推理引擎与 SQL 改写器（便于离线验证与单测）。
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> evaluateDeterministicRca(String rawSql,
                                                               String question,
                                                               String dbType,
                                                               Map<String, Object> slowQueryData,
                                                               Map<String, Object> blockingTreeData,
                                                               List<Map<String, Object>> explainRows,
                                                               Map<String, Object> indexReport) {
        List<Map<String, Object>> rootCauses = new ArrayList<>();
        List<Map<String, Object>> recommendedIndexes = new ArrayList<>();
        String sql = rawSql != null ? rawSql.trim() : "";

        // 1. 锁阻塞与死锁根因判定
        if (blockingTreeData != null) {
            int rootBlockers = ((Number) blockingTreeData.getOrDefault("rootBlockerCount", 0)).intValue();
            int totalBlocked = ((Number) blockingTreeData.getOrDefault("totalBlockedSessions", 0)).intValue();
            if (rootBlockers > 0 || totalBlocked > 0) {
                List<Map<String, Object>> roots = blockingTreeData.get("roots") instanceof List<?> l
                        ? (List<Map<String, Object>>) l : Collections.emptyList();
                String blockerDetail = roots.isEmpty() ? ""
                        : ("，首号源头会话 #" + roots.get(0).get("sessionId")
                        + "（已持有锁 " + roots.get(0).getOrDefault("waitSeconds", 0) + "s，阻塞下游 "
                        + roots.get(0).getOrDefault("downstreamBlockedCount", 0) + " 个会话）");
                rootCauses.add(rootCauseItem("RCA-LOCK-001", "CRITICAL", "LOCK_CONTENTION",
                        "检测到活跃锁等待阻塞链",
                        String.format("当前实例存在 %d 个源头持锁会话，共阻塞 %d 个业务会话%s；请优先排查长事务未提交或无索引更新导致的锁升级。",
                                rootBlockers, totalBlocked, blockerDetail),
                        "lock_blocking_tree_inspector", 98));
            }
            if (blockingTreeData.get("deadlocks") instanceof List<?> deadlocks && !deadlocks.isEmpty()) {
                rootCauses.add(rootCauseItem("RCA-LOCK-002", "CRITICAL", "DEADLOCK",
                        "检测到数据库事务死锁环路",
                        "近期存在 " + deadlocks.size() + " 条事务死锁记录，建议统一多行/多表加锁顺序并缩短事务持有时间。",
                        "lock_blocking_tree_inspector", 96));
            }
        }

        // 2. EXPLAIN 实时执行计划根因判定
        if (explainRows != null && !explainRows.isEmpty()) {
            boolean fullTableScan = false;
            boolean filesortOrTemp = false;
            long maxScanRows = 0L;
            String scanTable = "";
            for (Map<String, Object> row : explainRows) {
                String joined = String.valueOf(row).toUpperCase(Locale.ROOT);
                String typeVal = getIgnoreCaseStr(row, "type").toUpperCase(Locale.ROOT);
                String keyVal = getIgnoreCaseStr(row, "key");
                String extraVal = getIgnoreCaseStr(row, "Extra");
                String tblVal = getIgnoreCaseStr(row, "table");
                long estRows = parseLongSafe(row.get("rows"));
                if (estRows > maxScanRows) {
                    maxScanRows = estRows;
                    if (!tblVal.isEmpty()) scanTable = tblVal;
                }
                if ("ALL".equals(typeVal) || joined.contains("SEQ SCAN")
                        || ((keyVal.isEmpty() || "NULL".equalsIgnoreCase(keyVal)) && estRows >= 1000)) {
                    fullTableScan = true;
                    if (scanTable.isEmpty() && !tblVal.isEmpty()) scanTable = tblVal;
                }
                if (extraVal.toLowerCase(Locale.ROOT).contains("using filesort")
                        || extraVal.toLowerCase(Locale.ROOT).contains("using temporary")
                        || joined.contains("EXTERNAL MERGE")) {
                    filesortOrTemp = true;
                }
            }
            if (fullTableScan) {
                rootCauses.add(rootCauseItem("RCA-PLAN-001", "HIGH", "FULL_TABLE_SCAN",
                        "执行计划触发全表扫描（ALL / Seq Scan）",
                        String.format("表 %s 未命中有效索引，预估扫描行数约 %d 行，高并发下极易打满 CPU 与缓冲池 I/O。",
                                scanTable.isEmpty() ? "目标表" : scanTable, maxScanRows),
                        "explain_plan_analyzer", 95));
            }
            if (filesortOrTemp) {
                rootCauses.add(rootCauseItem("RCA-PLAN-002", "MEDIUM", "SORT_TEMP_TABLE",
                        "执行计划存在文件排序或临时表（Using filesort / temporary）",
                        "排序或分组字段未复用索引有序性，建议按等值列优先、排序列紧随的原则构建联合覆盖索引。",
                        "explain_plan_analyzer", 90));
            }
        }

        // 3. SQL 静态性能反模式根因判定
        if (!sql.isEmpty()) {
            String upper = sql.toUpperCase(Locale.ROOT);
            if (LEADING_WILDCARD_PATTERN.matcher(sql).find()) {
                rootCauses.add(rootCauseItem("RCA-SQL-001", "HIGH", "INDEX_INVALIDATION",
                        "前导通配符 LIKE '%...' 导致 B+Tree 索引失效",
                        "以 % 开头的模糊匹配无法利用索引有序性，将退化为全表/全索引扫描；建议改为前缀匹配或检索专用倒排索引。",
                        "sql_safety_sanitizer", 94));
            }
            Matcher fnMatcher = FUNC_ON_COL_WHERE_PATTERN.matcher(sql);
            if (fnMatcher.find()) {
                rootCauses.add(rootCauseItem("RCA-SQL-002", "HIGH", "INDEX_INVALIDATION",
                        "WHERE 过滤列被函数 " + fnMatcher.group(1).toUpperCase(Locale.ROOT) + "(...) 包裹导致索引失效",
                        "对列 " + fnMatcher.group(2) + " 执行函数运算会破坏索引下推，建议等价改写为原生范围区间比较。",
                        "sql_safety_sanitizer", 93));
            }
            if (upper.contains("SELECT *") || upper.contains("SELECT\t*")) {
                rootCauses.add(rootCauseItem("RCA-SQL-003", "MEDIUM", "OVER_FETCHING",
                        "使用 SELECT * 拉取全部列导致无法走覆盖索引",
                        "查询全部字段会增加回表随机 I/O 与网络传输开销，建议仅显式列出业务所需字段。",
                        "sql_safety_sanitizer", 85));
            }
            Matcher deepM = DEEP_LIMIT_PATTERN.matcher(sql);
            Matcher offsetM = OFFSET_LIMIT_PATTERN.matcher(sql);
            long detectedOffset = 0L;
            if (deepM.find()) {
                detectedOffset = parseLongSafe(deepM.group(1));
            } else if (offsetM.find()) {
                detectedOffset = parseLongSafe(offsetM.group(2));
            }
            if (detectedOffset >= 1000L) {
                rootCauses.add(rootCauseItem("RCA-SQL-004", "MEDIUM", "DEEP_PAGINATION",
                        "大偏移量深分页（OFFSET=" + detectedOffset + "）引发海量回表丢弃",
                        "数据库需先扫描并丢弃前 " + detectedOffset + " 行记录，建议改写为主键游标分页（WHERE id > :last_id ORDER BY id LIMIT N）或延迟关联。",
                        "sql_safety_sanitizer", 91));
            }
            if (upper.contains(" NOT IN ")) {
                rootCauses.add(rootCauseItem("RCA-SQL-005", "MEDIUM", "SUBQUERY_ANTI_PATTERN",
                        "NOT IN 过滤条件易引发索引退化与 NULL 语义陷阱",
                        "建议改写为 NOT EXISTS 或 LEFT JOIN ... WHERE right.key IS NULL。",
                        "sql_safety_sanitizer", 84));
            }
        }

        // 4. 实时慢查询统计热点判定
        if (slowQueryData != null) {
            long fullScans = ((Number) slowQueryData.getOrDefault("fullScanCount", 0L)).longValue();
            List<Map<String, Object>> items = slowQueryData.get("items") instanceof List<?> l
                    ? (List<Map<String, Object>>) l : Collections.emptyList();
            if (fullScans > 0 || (!items.isEmpty() && parseDoubleSafe(items.get(0).get("avgMs")) >= 500.0d)) {
                String topDigest = items.isEmpty() ? "" : String.valueOf(items.get(0).getOrDefault("digestText", ""));
                double topAvgMs = items.isEmpty() ? 0.0d : parseDoubleSafe(items.get(0).get("avgMs"));
                rootCauses.add(rootCauseItem("RCA-SLOW-001", "HIGH", "SLOW_QUERY_HOTSPOT",
                        "实例存在高频慢查询热点与全表扫描堆积",
                        String.format("共发现 %d 类全表扫描慢指纹，最慢 Top1 平均耗时 %.2f ms（指纹：%s）。",
                                fullScans, topAvgMs, topDigest.length() > 120 ? topDigest.substring(0, 120) + "..." : topDigest),
                        "slow_query_collector", 92));
            }
        }

        // 5. 汇聚索引建议与冗余索引提示
        if (indexReport != null) {
            if (indexReport.get("recommendations") instanceof List<?> recs) {
                for (Object item : recs) {
                    if (item instanceof Map<?, ?> m) {
                        Map<String, Object> idx = new LinkedHashMap<>();
                        idx.put("table", m.get("table"));
                        idx.put("indexName", m.get("indexName"));
                        idx.put("columns", m.get("columns"));
                        idx.put("ddl", m.get("ddl"));
                        idx.put("reason", m.get("reason"));
                        idx.put("estimatedSelectivity", m.get("estimatedSelectivity"));
                        recommendedIndexes.add(idx);
                    }
                }
            }
            if (!recommendedIndexes.isEmpty() && rootCauses.stream().noneMatch(r -> "RCA-PLAN-001".equals(r.get("code")))) {
                rootCauses.add(rootCauseItem("RCA-IDX-001", "MEDIUM", "MISSING_INDEX",
                        "核心过滤/关联/排序列缺少最优最左前缀联合索引",
                        "已基于语法树与基数选择性生成 " + recommendedIndexes.size() + " 条联合索引创建 DDL，建议审批后在线创建。",
                        "schema_and_index_inspector", 88));
            }
        }

        if (rootCauses.isEmpty()) {
            rootCauses.add(rootCauseItem("RCA-OK-000", "INFO", "HEALTHY",
                    "未检测到高危锁阻塞或明显 SQL 性能反模式",
                    "当前采集到的锁拓扑、慢查询与 SQL 结构整体健康；如仍有偶发抖动建议结合业务高峰期慢日志持续观察。",
                    "deterministic_rca_engine", 80));
        }

        // 严重度排序：CRITICAL > HIGH > MEDIUM > LOW > INFO
        rootCauses.sort(Comparator.comparingInt(r -> severityRank(String.valueOf(r.get("severity")))));

        String rewrittenSql = rewriteSqlDeterministically(sql, dbType);
        Map<String, Object> topCause = rootCauses.get(0);
        String summary = String.format("诊断完成：识别 %d 项根因（首要根因：[%s] %s），输出 %d 条索引优化建议。",
                rootCauses.size(), topCause.get("severity"), topCause.get("title"), recommendedIndexes.size());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rootCauses", rootCauses);
        out.put("recommendedIndexes", recommendedIndexes);
        out.put("rewrittenSql", rewrittenSql);
        out.put("summary", summary);
        return out;
    }

    /**
     * 确定性 SQL 等价/规范化改写（无需外部大模型即可产出安全改写建议）。
     */
    public static String rewriteSqlDeterministically(String rawSql, String dbType) {
        if (rawSql == null || rawSql.isBlank()) {
            return "";
        }
        String rewritten = rawSql.trim();
        List<String> notes = new ArrayList<>();

        // 1. YEAR(col) = YYYY -> col >= 'YYYY-01-01 00:00:00' AND col < '(YYYY+1)-01-01 00:00:00'
        Matcher ym = YEAR_EQ_PATTERN.matcher(rewritten);
        StringBuffer sb = new StringBuffer();
        boolean yearRewritten = false;
        while (ym.find()) {
            String col = ym.group(1);
            int year = Integer.parseInt(ym.group(2));
            String repl = col + " >= '" + year + "-01-01 00:00:00' AND " + col + " < '" + (year + 1) + "-01-01 00:00:00'";
            ym.appendReplacement(sb, Matcher.quoteReplacement(repl));
            yearRewritten = true;
        }
        ym.appendTail(sb);
        if (yearRewritten) {
            rewritten = sb.toString();
            notes.add("已将 YEAR(col)=YYYY 改写为可命中 B+Tree 索引的范围区间条件");
        }

        // 2. 深分页提示与游标模板注释
        Matcher dm = DEEP_LIMIT_PATTERN.matcher(rewritten);
        if (dm.find() && parseLongSafe(dm.group(1)) >= 1000L) {
            notes.add("建议将 LIMIT " + dm.group(1) + ", " + dm.group(2) + " 改写为基于主键游标的 WHERE id > :last_id ORDER BY id ASC LIMIT " + dm.group(2));
        }
        if (rewritten.toUpperCase(Locale.ROOT).contains("SELECT *")) {
            notes.add("请将 SELECT * 替换为实际业务字段以启用覆盖索引");
        }
        if (LEADING_WILDCARD_PATTERN.matcher(rewritten).find()) {
            notes.add("请移除 LIKE 前导通配符 '%' 或改用全文检索索引");
        }

        if (notes.isEmpty()) {
            return rewritten;
        }
        StringBuilder finalSql = new StringBuilder();
        for (String n : notes) {
            finalSql.append("-- [优化说明] ").append(n).append('\n');
        }
        finalSql.append(rewritten);
        return finalSql.toString();
    }

    private List<Map<String, Object>> probeReadOnlyExplainPlan(DbInstance instance, String dbType, String dbName, String sql) throws Exception {
        String clean = SqlQueryService.stripLeadingComments(sql).trim();
        if (clean.endsWith(";")) {
            clean = clean.substring(0, clean.length() - 1).trim();
        }
        // 二次强制只读验证，绝不执行 EXPLAIN ANALYZE
        SqlQueryService.validateReadOnlySql(clean, false, dbType);
        String explainSql = "EXPLAIN " + clean;
        String pwd = dbInstanceService.resolvePassword(instance);
        String chosenUrl = (instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().isBlank())
                ? instance.getReadOnlyJdbcUrl().trim() : instance.getJdbcUrl();
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, chosenUrl, dbName);

        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), pwd, EXPLAIN_TIMEOUT_SEC)) {
            try { conn.setReadOnly(true); } catch (Exception ignored) {}
            if (dbName != null && !dbName.isBlank()) {
                try { conn.setCatalog(dbName); } catch (Exception ignored) {}
            }
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(EXPLAIN_TIMEOUT_SEC);
                st.setMaxRows(MAX_EXPLAIN_ROWS);
                try (ResultSet rs = st.executeQuery(explainSql)) {
                    ResultSetMetaData md = rs.getMetaData();
                    int cc = md.getColumnCount();
                    while (rs.next() && rows.size() < MAX_EXPLAIN_ROWS) {
                        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= cc; i++) {
                            String col = md.getColumnLabel(i);
                            if (col == null || col.isBlank()) col = md.getColumnName(i);
                            row.put(col, rs.getObject(i));
                        }
                        rows.add(row);
                    }
                }
            }
        }
        return rows;
    }

    private static List<Map<String, Object>> summarizeSlowItems(List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) return Collections.emptyList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < Math.min(5, items.size()); i++) {
            Map<String, Object> it = items.get(i);
            Map<String, Object> compact = new LinkedHashMap<>();
            compact.put("digestText", it.get("digestText"));
            compact.put("execCount", it.get("execCount"));
            compact.put("avgMs", it.get("avgMs"));
            compact.put("fullScan", it.get("fullScan"));
            out.add(compact);
        }
        return out;
    }

    private static Map<String, Object> buildEvidenceStep(int step, String tool, String status,
                                                         long durationMs, String summary, Map<String, Object> data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("step", step);
        m.put("tool", tool);
        m.put("status", status);
        m.put("durationMs", Math.max(0L, durationMs));
        m.put("summary", summary);
        m.put("data", data != null ? data : Collections.emptyMap());
        return m;
    }

    private static Map<String, Object> rootCauseItem(String code, String severity, String category,
                                                     String title, String detail, String evidenceRef, int confidence) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("severity", severity);
        m.put("category", category);
        m.put("title", title);
        m.put("detail", detail);
        m.put("evidenceRef", evidenceRef);
        m.put("confidence", confidence);
        return m;
    }

    private static int severityRank(String sev) {
        return switch (sev != null ? sev.toUpperCase(Locale.ROOT) : "") {
            case "CRITICAL" -> 0;
            case "HIGH" -> 1;
            case "MEDIUM" -> 2;
            case "LOW" -> 3;
            default -> 4;
        };
    }

    private static String extractEmbeddedSql(String text) {
        if (text == null || text.isBlank()) return "";
        Matcher m = EMBEDDED_SQL_PATTERN.matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    @SuppressWarnings("unchecked")
    private static String formatReadableSummary(Map<String, Object> report) {
        StringBuilder sb = new StringBuilder();
        sb.append(report.getOrDefault("summary", "AI DBA 诊断完成")).append('\n');
        if (report.get("rootCauses") instanceof List<?> list && !list.isEmpty()) {
            sb.append("主要根因：\n");
            for (Object o : list) {
                if (o instanceof Map<?, ?> rc) {
                    sb.append("- [").append(rc.get("severity")).append("] ")
                            .append(rc.get("title")).append("：").append(rc.get("detail")).append('\n');
                }
            }
        }
        if (report.get("recommendedIndexes") instanceof List<?> idxs && !idxs.isEmpty()) {
            sb.append("推荐索引：\n");
            for (Object o : idxs) {
                if (o instanceof Map<?, ?> idx && idx.get("ddl") != null) {
                    sb.append("- ").append(idx.get("ddl")).append('\n');
                }
            }
        }
        return sb.toString().trim();
    }

    private static String getIgnoreCaseStr(Map<String, Object> row, String key) {
        if (row == null) return "";
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key) && e.getValue() != null) {
                return String.valueOf(e.getValue()).trim();
            }
        }
        return "";
    }

    private static long parseLongSafe(Object val) {
        if (val == null) return 0L;
        if (val instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(val).trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    private static double parseDoubleSafe(Object val) {
        if (val == null) return 0.0d;
        if (val instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(val).trim());
        } catch (Exception e) {
            return 0.0d;
        }
    }

    private static String safeMsg(Exception ex) {
        if (ex == null) return "未知异常";
        return ex.getMessage() != null && !ex.getMessage().isBlank() ? ex.getMessage() : ex.getClass().getSimpleName();
    }
}
