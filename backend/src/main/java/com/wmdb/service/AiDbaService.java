package com.wmdb.service;

import com.wmdb.model.SysUser;
import com.wmdb.security.AiSqlSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AI DBA 高阶服务
 * <p>
 * 基于已配置的大模型与只读工具链提供数据库技术问答与根因排障诊断，并在出站前强制执行敏感字面量与凭据清洗（P1）。
 * </p>
 *
 * @author wm
 */
@Slf4j
@Service
public class AiDbaService {

    private final AiService aiService;

    @Autowired(required = false)
    private AiAgentService aiAgentService;

    @Autowired(required = false)
    private AiSchemaContextService aiSchemaContextService;

    @Value("${wmdb.ai.sanitize-sql-literals:true}")
    private boolean sanitizeSqlLiterals = true;

    public AiDbaService(AiService aiService) {
        this.aiService = aiService;
    }

    public void setAiAgentService(AiAgentService aiAgentService) {
        this.aiAgentService = aiAgentService;
    }

    /**
     * 数据库问答 (AI Copilot / 知识库问答)
     */
    public String askDatabaseQuestion(String question) {
        log.debug("AI DBA question received, length={}", question == null ? 0 : question.length());
        String safeQuestion = sanitizeSqlLiterals ? AiSqlSanitizer.scrubFreeTextForLlm(question) : question;
        String sysPrompt = "你是一个全能的 AI DBA (Database Administrator) 助手，具备深厚的 Oracle, MySQL, PostgreSQL 等数据库知识。请专业、准确地回答用户的数据库技术问题。";
        return aiService.callLlm(sysPrompt, safeQuestion);
    }

    /**
     * 带库表上下文与只读工具链的 AI DBA 问答与根因排障诊断。
     */
    public Map<String, Object> askDatabaseQuestionWithRca(SysUser user,
                                                          Long instanceId,
                                                          String dbName,
                                                          String sql,
                                                          String question) {
        AiAgentService agent = aiAgentService != null ? aiAgentService : new AiAgentService();
        Map<String, Object> rca = agent.diagnose(user, AiAgentService.DiagnoseRequest.builder()
                .instanceId(instanceId)
                .dbName(dbName)
                .sql(sql)
                .question(question)
                .includeLlmSynthesis(true)
                .build());

        String safeQuestion = sanitizeSqlLiterals ? AiSqlSanitizer.scrubFreeTextForLlm(question) : question;
        String schemaCtx = "";
        if (aiSchemaContextService != null && user != null && instanceId != null && dbName != null && !dbName.isBlank()) {
            try {
                schemaCtx = aiSchemaContextService.loadPermittedSchemaContext(user, instanceId, dbName, null);
            } catch (Exception ignored) {
            }
        }

        String answer = rca.get("llmSynthesis") != null ? String.valueOf(rca.get("llmSynthesis")) : null;
        if ((answer == null || answer.isBlank()) && safeQuestion != null && !safeQuestion.isBlank() && aiService != null) {
            String prompt = schemaCtx.isBlank() ? safeQuestion : (safeQuestion + "\n\n参考表结构：\n" + schemaCtx);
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
        return out;
    }
}
