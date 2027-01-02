package com.wmdb.service;

import com.wmdb.model.SysUser;
import com.wmdb.security.AiSqlSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI DBA 高阶服务
 * <p>
 * 基于已配置的大模型与只读工具链提供数据库技术问答与根因排障诊断：
 * 1. Top-K 相关表结构 Schema-RAG 检索器（{@link #selectTopKRelevantTables}），按 SQL 引用表、标识符词干、列名与表注释相关性精准裁剪上下文；
 * 2. 出站强制字面量与敏感凭据剥离（{@link AiSqlSanitizer}），杜绝业务明文字面量经外部模型出境。
 * </p>
 *
 * @author wm
 */
@Slf4j
@Service
public class AiDbaService {

    public static final int DEFAULT_SCHEMA_RAG_TOP_K = 8;

    private static final Pattern SQL_TABLE_REF_PATTERN = Pattern.compile(
            "(?i)\\b(?:FROM|JOIN|UPDATE|INTO|TABLE)\\s+[`\"]?(?:[A-Za-z0-9_$]+\\.)?([A-Za-z0-9_$]{2,64})[`\"]?");
    private static final Pattern IDENTIFIER_TOKEN_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{1,63}");
    private static final Pattern CJK_SEQUENCE_PATTERN = Pattern.compile("[\\u4e00-\\u9fa5]{2,16}");
    private static final Pattern SINGLE_QUOTED_LITERAL_PATTERN = Pattern.compile("'(?:''|\\\\'|[^'])*'");
    private static final Pattern SCHEMA_CTX_TABLE_LINE = Pattern.compile("^-\\s*表\\s+([A-Za-z0-9_$]+)\\s*\\((.*)\\)\\s*$");

    private static final Set<String> SQL_STOP_WORDS = Set.of(
            "select", "from", "where", "join", "inner", "left", "right", "outer", "full", "cross",
            "group", "order", "having", "limit", "offset", "union", "distinct", "insert", "into",
            "values", "update", "delete", "create", "alter", "drop", "table", "index", "view",
            "and", "or", "not", "null", "true", "false", "between", "like", "exists", "case",
            "when", "then", "else", "end", "asc", "desc", "count", "sum", "avg", "min", "max",
            "with", "over", "partition", "explain", "analyze", "varchar", "bigint", "int", "text",
            "datetime", "timestamp", "decimal", "default", "primary", "key"
    );

    private final AiService aiService;

    @Autowired(required = false)
    private AiAgentService aiAgentService;

    @Autowired(required = false)
    private AiSchemaContextService aiSchemaContextService;

    @Value("${wmdb.ai.sanitize-sql-literals:true}")
    private boolean sanitizeSqlLiterals = true;

    @Value("${wmdb.ai.schema-rag-top-k:8}")
    private int schemaRagTopK = DEFAULT_SCHEMA_RAG_TOP_K;

    public AiDbaService(AiService aiService) {
        this.aiService = aiService;
    }

    public void setAiAgentService(AiAgentService aiAgentService) {
        this.aiAgentService = aiAgentService;
    }

    public void setAiSchemaContextService(AiSchemaContextService aiSchemaContextService) {
        this.aiSchemaContextService = aiSchemaContextService;
    }

    public void setSchemaRagTopK(int schemaRagTopK) {
        this.schemaRagTopK = schemaRagTopK > 0 ? Math.min(schemaRagTopK, 30) : DEFAULT_SCHEMA_RAG_TOP_K;
    }

    /**
     * Schema-RAG 候选表摘要结构
     */
    public record TableRagCandidate(
            String tableName,
            List<String> columns,
            String comment,
            String rawLine) {
    }

    /**
     * 纯函数 Top-K 相关表名 Schema-RAG 选择器（仅表名集合输入）
     */
    public static List<String> selectTopKRelevantTables(String queryOrSql,
                                                        Collection<String> candidateTables,
                                                        int topK) {
        if (candidateTables == null || candidateTables.isEmpty()) {
            return Collections.emptyList();
        }
        List<TableRagCandidate> candidates = new ArrayList<>(candidateTables.size());
        for (String tbl : candidateTables) {
            if (tbl != null && !tbl.isBlank()) {
                candidates.add(new TableRagCandidate(tbl.trim(), Collections.emptyList(), "", ""));
            }
        }
        List<TableRagCandidate> ranked = selectTopKRelevantTables(queryOrSql, candidates, topK);
        List<String> names = new ArrayList<>(ranked.size());
        for (TableRagCandidate c : ranked) {
            names.add(c.tableName());
        }
        return names;
    }

    /**
     * 纯函数 Top-K 相关表结构 Schema-RAG 检索器（综合 SQL 显式表引用、标识符词干、字段名及中文注释语义打分）
     */
    public static List<TableRagCandidate> selectTopKRelevantTables(String queryOrSql,
                                                                   List<TableRagCandidate> candidates,
                                                                   int topK) {
        if (candidates == null || candidates.isEmpty()) {
            return Collections.emptyList();
        }
        int limit = Math.max(1, Math.min(topK <= 0 ? DEFAULT_SCHEMA_RAG_TOP_K : topK, 30));
        String input = queryOrSql == null ? "" : queryOrSql.trim();
        if (input.isEmpty()) {
            return new ArrayList<>(candidates.subList(0, Math.min(limit, candidates.size())));
        }

        Set<String> explicitSqlTables = extractReferencedTableNames(input);
        Set<String> queryTokens = extractQueryTokens(input);
        List<String> cjkGrams = extractCjkBigrams(input);
        String lowerInput = input.toLowerCase(Locale.ROOT);

        record ScoredCandidate(TableRagCandidate candidate, int score, int originalIndex) {
        }

        List<ScoredCandidate> scored = new ArrayList<>(candidates.size());
        for (int idx = 0; idx < candidates.size(); idx++) {
            TableRagCandidate cand = candidates.get(idx);
            if (cand == null || cand.tableName() == null || cand.tableName().isBlank()) {
                continue;
            }
            String tblLower = cand.tableName().trim().toLowerCase(Locale.ROOT);
            int score = 0;

            // 1. SQL FROM / JOIN / UPDATE / INTO 直接命中
            if (explicitSqlTables.contains(tblLower)) {
                score += 120;
            }
            // 2. 完整表名出现在问题或 SQL 中
            if (lowerInput.contains(tblLower)) {
                score += 65;
            }
            // 3. 蛇形词干重合（如 order_items <-> orders / order / item）
            Set<String> tableStems = splitSnakeStems(tblLower);
            for (String qTok : queryTokens) {
                if (qTok.equals(tblLower)) {
                    score += 50;
                } else if (tableStems.contains(qTok) || matchesPluralStem(qTok, tableStems)) {
                    score += 24;
                }
            }
            // 4. 字段名命中（支持用户按字段名提问，如 "buyer_phone 在哪张表"）
            if (cand.columns() != null) {
                int colHits = 0;
                for (String col : cand.columns()) {
                    if (col == null || col.isBlank()) continue;
                    String colLower = col.trim().toLowerCase(Locale.ROOT);
                    if (queryTokens.contains(colLower)) {
                        score += 18;
                        colHits++;
                    } else {
                        for (String colStem : splitSnakeStems(colLower)) {
                            if (colStem.length() >= 3 && queryTokens.contains(colStem)) {
                                score += 6;
                                colHits++;
                                break;
                            }
                        }
                    }
                    if (colHits >= 6) break;
                }
            }
            // 5. 表注释 / 字段注释中文二元词命中
            String commentText = ((cand.comment() != null ? cand.comment() : "") + " "
                    + (cand.rawLine() != null ? cand.rawLine() : "")).trim();
            if (!commentText.isEmpty() && !cjkGrams.isEmpty()) {
                int cjkHits = 0;
                for (String bg : cjkGrams) {
                    if (commentText.contains(bg)) {
                        score += 14;
                        if (++cjkHits >= 5) break;
                    }
                }
            }

            scored.add(new ScoredCandidate(cand, score, idx));
        }

        scored.sort((a, b) -> {
            int cmp = Integer.compare(b.score(), a.score());
            return cmp != 0 ? cmp : Integer.compare(a.originalIndex(), b.originalIndex());
        });

        List<TableRagCandidate> out = new ArrayList<>(Math.min(limit, scored.size()));
        for (int i = 0; i < Math.min(limit, scored.size()); i++) {
            out.add(scored.get(i).candidate());
        }
        return out;
    }

    /**
     * 对 {@link AiSchemaContextService} 加载的全量表结构上下文按 Top-K Schema-RAG 精准裁剪。
     */
    public static String filterSchemaContextTopK(String fullSchemaContext, String queryOrSql, int topK) {
        if (fullSchemaContext == null || fullSchemaContext.isBlank()) {
            return "";
        }
        String[] lines = fullSchemaContext.split("\\r?\\n");
        StringBuilder header = new StringBuilder();
        List<TableRagCandidate> tableCandidates = new ArrayList<>();

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            Matcher m = SCHEMA_CTX_TABLE_LINE.matcher(trimmed);
            if (m.matches()) {
                String tblName = m.group(1);
                String colsBody = m.group(2);
                List<String> colNames = new ArrayList<>();
                for (String seg : colsBody.split(",")) {
                    String s = seg.trim();
                    if (!s.isEmpty()) {
                        int sp = s.indexOf(' ');
                        colNames.add(sp > 0 ? s.substring(0, sp).trim() : s);
                    }
                }
                tableCandidates.add(new TableRagCandidate(tblName, colNames, colsBody, trimmed));
            } else if (tableCandidates.isEmpty()) {
                header.append(trimmed).append('\n');
            }
        }

        if (tableCandidates.isEmpty()) {
            return fullSchemaContext;
        }
        List<TableRagCandidate> selected = selectTopKRelevantTables(queryOrSql, tableCandidates, topK);
        StringBuilder out = new StringBuilder(header);
        for (TableRagCandidate c : selected) {
            out.append(c.rawLine()).append('\n');
        }
        return out.toString().trim();
    }

    /**
     * 出站大模型调用强制脱敏：无论配置开关如何，任何发往外部 AI 端点的 SQL 与文本均强制剥离字面量与敏感凭据。
     */
    public static String sanitizeOutboundPromptForAi(String rawQuestionOrPrompt, String rawSql, String dbType) {
        String safeQuestion = sanitizeFreeTextAndEmbeddedSql(rawQuestionOrPrompt, dbType);
        String safeSql = (rawSql != null && !rawSql.isBlank())
                ? AiSqlSanitizer.sanitizeSqlForLlm(rawSql, dbType)
                : "";
        if (safeQuestion.isEmpty()) {
            return safeSql;
        }
        if (safeSql.isEmpty()) {
            return safeQuestion;
        }
        return safeQuestion + "\n\n待分析脱敏 SQL：\n" + safeSql;
    }

    /**
     * 数据库问答 (AI Copilot / 知识库问答) — 出站前强制剥离全部 SQL 字面量与敏感文本
     */
    public String askDatabaseQuestion(String question) {
        log.debug("AI DBA question received, length={}", question == null ? 0 : question.length());
        String safeQuestion = sanitizeFreeTextAndEmbeddedSql(question, "mysql");
        String sysPrompt = "你是一个全能的 AI DBA (Database Administrator) 助手，具备深厚的 Oracle, MySQL, PostgreSQL 等数据库知识。请专业、准确地回答用户的数据库技术问题。";
        return aiService.callLlm(sysPrompt, safeQuestion);
    }

    /**
     * 带库表上下文（Schema-RAG Top-K 裁剪）与只读工具链的 AI DBA 问答与根因排障诊断。
     */
    public Map<String, Object> askDatabaseQuestionWithRca(SysUser user,
                                                          Long instanceId,
                                                          String dbName,
                                                          String sql,
                                                          String question) {
        AiAgentService agent = aiAgentService != null ? aiAgentService : new AiAgentService();
        // 注意：AiAgentService 内部在本地完成 AST/EXPLAIN 根因检测，并在调用外部 LLM 时同样强制执行 AiSqlSanitizer
        Map<String, Object> rca = agent.diagnose(user, AiAgentService.DiagnoseRequest.builder()
                .instanceId(instanceId)
                .dbName(dbName)
                .sql(sql)
                .question(question)
                .includeLlmSynthesis(true)
                .build());

        String combinedQuery = ((sql != null ? sql : "") + "\n" + (question != null ? question : "")).trim();
        String safePromptBody = sanitizeOutboundPromptForAi(question, sql, "mysql");

        String schemaCtx = "";
        List<String> selectedRagTables = Collections.emptyList();
        if (aiSchemaContextService != null && user != null && instanceId != null && dbName != null && !dbName.isBlank()) {
            try {
                String fullSchema = aiSchemaContextService.loadPermittedSchemaContext(user, instanceId, dbName, null);
                int effectiveTopK = schemaRagTopK > 0 ? schemaRagTopK : DEFAULT_SCHEMA_RAG_TOP_K;
                schemaCtx = filterSchemaContextTopK(fullSchema, combinedQuery, effectiveTopK);
                selectedRagTables = extractTableNamesFromSchemaContext(schemaCtx);
            } catch (Exception ignored) {
            }
        }

        String answer = rca.get("llmSynthesis") != null ? String.valueOf(rca.get("llmSynthesis")) : null;
        if ((answer == null || answer.isBlank()) && !safePromptBody.isBlank() && aiService != null) {
            String prompt = schemaCtx.isBlank()
                    ? safePromptBody
                    : (safePromptBody + "\n\nSchema-RAG Top-K 相关表结构：\n" + schemaCtx);
            String llmAns = aiService.callLlm(
                    "你是一个全能的 AI DBA 助手，请结合用户问题与脱敏后的数据库诊断证据给出专业答复。",
                    prompt);
            if (llmAns != null && !llmAns.contains("(AI 提示)") && !llmAns.contains("未配置真实 API Key")) {
                answer = llmAns;
            }
        }
        if (answer == null || answer.isBlank()) {
            answer = String.valueOf(rca.getOrDefault("summary", "已完成数据库只读诊断分析"));
        }

        Map<String, Object> out = new LinkedHashMap<>(rca);
        out.put("answer", answer);
        out.put("sanitizedOutboundSql", sql != null && !sql.isBlank() ? AiSqlSanitizer.sanitizeSqlForLlm(sql, "mysql") : "");
        out.put("schemaRagTopKTables", selectedRagTables);
        return out;
    }

    private static String sanitizeFreeTextAndEmbeddedSql(String text, String dbType) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String trimmed = text.trim();
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (upper.startsWith("SELECT ") || upper.startsWith("WITH ") || upper.startsWith("UPDATE ")
                || upper.startsWith("DELETE ") || upper.startsWith("INSERT ")) {
            return AiSqlSanitizer.sanitizeSqlForLlm(trimmed, dbType);
        }
        // 剥离混合问答文本中的单引号 SQL 字符串字面量并执行敏感模式兜底清洗
        String withoutQuotedLiterals = SINGLE_QUOTED_LITERAL_PATTERN.matcher(trimmed)
                .replaceAll("'" + AiSqlSanitizer.REDACTED_STR_PLACEHOLDER + "'");
        return AiSqlSanitizer.scrubFreeTextForLlm(withoutQuotedLiterals);
    }

    private static Set<String> extractReferencedTableNames(String text) {
        Set<String> tables = new LinkedHashSet<>();
        Matcher m = SQL_TABLE_REF_PATTERN.matcher(text);
        while (m.find()) {
            String t = m.group(1);
            if (t != null && !t.isBlank()) {
                String lower = t.toLowerCase(Locale.ROOT);
                if (!SQL_STOP_WORDS.contains(lower)) {
                    tables.add(lower);
                }
            }
        }
        return tables;
    }

    private static Set<String> extractQueryTokens(String text) {
        Set<String> tokens = new LinkedHashSet<>();
        Matcher m = IDENTIFIER_TOKEN_PATTERN.matcher(text);
        while (m.find()) {
            String tok = m.group().toLowerCase(Locale.ROOT);
            if (!SQL_STOP_WORDS.contains(tok)) {
                tokens.add(tok);
                tokens.addAll(splitSnakeStems(tok));
            }
        }
        return tokens;
    }

    private static Set<String> splitSnakeStems(String identifier) {
        Set<String> stems = new LinkedHashSet<>();
        if (identifier == null || identifier.isEmpty()) return stems;
        for (String part : identifier.toLowerCase(Locale.ROOT).split("_+")) {
            if (part.length() >= 2 && !SQL_STOP_WORDS.contains(part)) {
                stems.add(part);
                if (part.length() > 3 && part.endsWith("s")) {
                    stems.add(part.substring(0, part.length() - 1));
                }
            }
        }
        return stems;
    }

    private static boolean matchesPluralStem(String token, Set<String> tableStems) {
        if (token.length() > 3 && token.endsWith("s") && tableStems.contains(token.substring(0, token.length() - 1))) {
            return true;
        }
        return tableStems.contains(token + "s");
    }

    private static List<String> extractCjkBigrams(String text) {
        Set<String> grams = new LinkedHashSet<>();
        Matcher m = CJK_SEQUENCE_PATTERN.matcher(text);
        while (m.find()) {
            String seq = m.group();
            for (int i = 0; i < seq.length() - 1; i++) {
                grams.add(seq.substring(i, i + 2));
                if (grams.size() >= 24) return new ArrayList<>(grams);
            }
        }
        return new ArrayList<>(grams);
    }

    private static List<String> extractTableNamesFromSchemaContext(String schemaCtx) {
        if (schemaCtx == null || schemaCtx.isBlank()) return Collections.emptyList();
        List<String> names = new ArrayList<>();
        for (String line : schemaCtx.split("\\r?\\n")) {
            Matcher m = SCHEMA_CTX_TABLE_LINE.matcher(line.trim());
            if (m.matches()) {
                names.add(m.group(1));
            }
        }
        return names;
    }
}
