package com.wmdb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.model.AiModelConfigDTO.ProviderDetail;
import com.wmdb.security.AiSqlSanitizer;
import com.wmdb.security.OutboundUrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 智能治理服务（集成出口 SSRF 防护、单例 ObjectMapper 与复用无重定向 RestTemplate）
 */
@Slf4j
@Service
public class AiService {

    @Value("${wmdb.ai.api-key:mock-api-key}")
    private String defaultApiKey;

    @Value("${wmdb.ai.endpoint:https://api.deepseek.com/chat/completions}")
    private String defaultApiEndpoint;

    @Value("${wmdb.ai.model:deepseek-chat}")
    private String defaultModelName;

    @Value("${wmdb.ai.sanitize-sql-literals:true}")
    private boolean sanitizeSqlLiterals = true;

    private final AiConfigService aiConfigService;
    private final ObjectMapper objectMapper;
    private final OutboundUrlValidator outboundUrlValidator;
    private final RestTemplate sharedRestTemplate;

    public AiService(AiConfigService aiConfigService,
                     ObjectMapper objectMapper,
                     OutboundUrlValidator outboundUrlValidator) {
        this.aiConfigService = aiConfigService;
        this.objectMapper = objectMapper;
        this.outboundUrlValidator = outboundUrlValidator;
        this.sharedRestTemplate = new RestTemplate(OutboundUrlValidator.createNoRedirectRequestFactory(5000, 30000));
    }

    public String callLlm(String systemPrompt, String userMessage) {
        ProviderDetail provider = aiConfigService.getActiveProviderDetail();

        String endpoint = (provider != null && provider.getEndpoint() != null && !provider.getEndpoint().isEmpty())
                ? provider.getEndpoint().trim() : defaultApiEndpoint;
        String model = (provider != null && provider.getModel() != null && !provider.getModel().isEmpty())
                ? provider.getModel() : defaultModelName;
        String apiKey = (provider != null && provider.getApiKey() != null) ? provider.getApiKey().trim() : "";

        if (apiKey.isEmpty() && !"mock-api-key".equals(defaultApiKey)) {
            apiKey = defaultApiKey;
        }

        boolean isOllama = provider != null && "ollama".equalsIgnoreCase(provider.getProviderId());
        if (!isOllama && (apiKey.isEmpty() || "mock-api-key".equals(apiKey))) {
            return "{\"content\": \"(AI 提示) 当前大模型【" + (provider != null ? provider.getProviderName() : "DeepSeek") + "】尚未配置真实 API Key。请前往【系统与流程 -> AI 模型配置】页面配置 API Key 并测试连通性。\"}";
        }

        // S8: 每次调用前校验 SSRF，防止 DNS 重绑定或恶意配置端点
        String ssrfError = outboundUrlValidator.validateLlmEndpoint(endpoint, provider != null ? provider.getProviderId() : null);
        if (ssrfError != null) {
            log.warn("LLM 出口地址被安全拦截: {}", ssrfError);
            return "【AI 安全拦截】目标端点未通过出口安全策略校验，请检查 AI 模型配置。";
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (!apiKey.isEmpty()) {
            headers.setBearerAuth(apiKey);
        }

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("model", model);
        requestBody.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userMessage)
        ));
        if (provider != null && provider.getTemperature() != null) {
            requestBody.put("temperature", provider.getTemperature());
        }
        if (provider != null && provider.getMaxTokens() != null) {
            requestBody.put("max_tokens", provider.getMaxTokens());
        }

        try {
            ResponseEntity<String> response = sharedRestTemplate.postForEntity(endpoint, new HttpEntity<>(requestBody, headers), String.class);
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                return "【AI 远端异常】大模型返回非成功状态码 (HTTP " + response.getStatusCode().value() + ")。";
            }
            JsonNode root = objectMapper.readTree(response.getBody());
            JsonNode choices = root.path("choices");
            if (choices.isArray() && !choices.isEmpty()) {
                return choices.get(0).path("message").path("content").asText("");
            }
            // 不回显外部原始 HTTP 响应体
            return "【AI 响应解析异常】目标接口未返回兼容的 OpenAI 响应结构。";
        } catch (HttpClientErrorException e) {
            int code = e.getStatusCode().value();
            log.warn("大模型调用返回客户端异常 HTTP {}", code);
            if (code == 401) {
                return "【AI 调用异常 401】API Key 认证失败或已失效，请重新配置有效的 Key。";
            } else if (code == 429) {
                return "【AI 调用异常 429】大模型调用频次超限或账户余额不足，请稍后重试。";
            }
            return "【AI 调用异常】HTTP " + code;
        } catch (HttpServerErrorException e) {
            log.error("大模型服务端内部异常 HTTP {}", e.getStatusCode().value());
            return "【AI 远端异常】大模型平台服务端暂时不可用 (HTTP " + e.getStatusCode().value() + ")，请稍后重试。";
        } catch (Exception e) {
            log.error("LLM 调用失败: {}", e.getMessage());
            return "【AI 服务连接失败】请检查【AI 模型配置】中的端点与网络连通性。";
        }
    }

    public Map<String, Object> textToSql(String prompt, String dbType) {
        return textToSql(prompt, dbType, "");
    }

    public Map<String, Object> textToSql(String prompt, String dbType, String schemaContext) {
        StringBuilder sysPrompt = new StringBuilder("你是一个精通 " + dbType + " 的高级数据库工程师。请将用户的自然语言意图转换为准确、可直接执行的 SQL 语句。请严格以 JSON 格式返回，包含 'sql' 和 'explanation' 两个字段。");
        if (schemaContext != null && !schemaContext.isBlank()) {
            sysPrompt.append("\n\n请严格依据以下目标数据库真实表结构编写 SQL，切勿杜撰不存在的表名或字段名：\n").append(schemaContext);
        }
        String response = callLlm(sysPrompt.toString(), prompt);

        if (response.contains("(AI 提示)") || response.contains("未配置真实 API Key")) {
            Map<String, Object> result = new HashMap<>();
            result.put("sql", "SELECT * FROM dual; /* 请在【AI 模型配置】中配置真实 API Key */");
            result.put("explanation", response);
            return result;
        }

        try {
            String jsonStr = response.trim();
            if (jsonStr.startsWith("```json")) jsonStr = jsonStr.substring(7);
            if (jsonStr.startsWith("```")) jsonStr = jsonStr.substring(3);
            if (jsonStr.endsWith("```")) jsonStr = jsonStr.substring(0, jsonStr.length() - 3);
            return objectMapper.readValue(jsonStr.trim(), Map.class);
        } catch (Exception e) {
            return Map.of("sql", "", "explanation", response);
        }
    }

    public String optimizeSql(String sql) {
        return optimizeSql(sql, "");
    }

    public String optimizeSql(String sql, String schemaContext) {
        String safeSql = sanitizeSqlLiterals ? AiSqlSanitizer.sanitizeSqlForLlm(sql, null) : sql;
        String sys = "你是一位资深的 DBA 专家。请对以下 SQL 进行深度性能审查，指出全表扫描、隐式转换、索引失效等风险，并给出具体索引与改写优化建议。";
        if (schemaContext != null && !schemaContext.isBlank()) {
            sys += "\n\n参考目标库真实表结构：\n" + schemaContext;
        }
        return callLlm(sys, safeSql);
    }

    public String explainSql(String sql) {
        return explainSql(sql, "");
    }

    public String explainSql(String sql, String schemaContext) {
        String safeSql = sanitizeSqlLiterals ? AiSqlSanitizer.sanitizeSqlForLlm(sql, null) : sql;
        String sys = "你是一位数据库技术专家。请通俗易懂地解释以下 SQL 语句的业务意图、涉及的表和字段以及执行逻辑。";
        if (schemaContext != null && !schemaContext.isBlank()) {
            sys += "\n\n参考目标库真实表结构：\n" + schemaContext;
        }
        return callLlm(sys, safeSql);
    }

    public String rewriteSql(String sql) {
        return rewriteSql(sql, "");
    }

    public String rewriteSql(String sql, String schemaContext) {
        String safeSql = sanitizeSqlLiterals ? AiSqlSanitizer.sanitizeSqlForLlm(sql, null) : sql;
        String sys = "你是一位数据库开发与架构专家。请将以下 SQL 重写为更加规范、执行性能更好且语义等价的 SQL 语句，并附带重写理由。";
        if (schemaContext != null && !schemaContext.isBlank()) {
            sys += "\n\n参考目标库真实表结构：\n" + schemaContext;
        }
        return callLlm(sys, safeSql);
    }

    public String riskAnalyzeSql(String sql) {
        return riskAnalyzeSql(sql, "");
    }

    public String riskAnalyzeSql(String sql, String schemaContext) {
        String safeSql = sanitizeSqlLiterals ? AiSqlSanitizer.sanitizeSqlForLlm(sql, null) : sql;
        String sys = "你是一位数据库安全与合规专家。请对以下 SQL 进行严格的安全与风险审计，给出安全评级与防范建议。";
        if (schemaContext != null && !schemaContext.isBlank()) {
            sys += "\n\n参考目标库真实表结构：\n" + schemaContext;
        }
        return callLlm(sys, safeSql);
    }

    public String explainExecutionPlan(String planStr) {
        String safePlan = sanitizeSqlLiterals ? AiSqlSanitizer.scrubFreeTextForLlm(planStr) : planStr;
        return callLlm("你是一位数据库性能调优专家。请逐行解释这段数据库 EXPLAIN 执行计划并指出性能瓶颈与索引建议。", safePlan);
    }

    public String diagnoseError(String errorLog) {
        String safeLog = sanitizeSqlLiterals ? AiSqlSanitizer.scrubFreeTextForLlm(errorLog) : errorLog;
        return callLlm("你是一个数据库故障排查专家。请分析这段数据库错误日志并给出排查与解决建议。", safeLog);
    }

    public String inspectDatabase(String metricsJson) {
        return callLlm("你是一个专业 AI DBA。请分析这份数据库监控指标并评估当前健康度与容量瓶颈。", metricsJson);
    }
}
