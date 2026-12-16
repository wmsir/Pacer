package com.wmdb.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * AI DBA 高阶服务
 * <p>
 * 基于已配置的大模型提供数据库技术问答。
 * </p>
 *
 * @author wm
 */
@Slf4j
@Service
public class AiDbaService {

    private final AiService aiService;

    public AiDbaService(AiService aiService) {
        this.aiService = aiService;
    }

    /**
     * 数据库问答 (AI Copilot / 知识库问答)
     */
    public String askDatabaseQuestion(String question) {
        log.debug("AI DBA question received, length={}", question == null ? 0 : question.length());
        // 复用 AiService 的底层通道，封装特定的系统提示词
        String sysPrompt = "你是一个全能的 AI DBA (Database Administrator) 助手，具备深厚的 Oracle, MySQL, PostgreSQL 等数据库知识。请专业、准确地回答用户的数据库技术问题。";
        return aiService.callLlm(sysPrompt, question);
    }
}
