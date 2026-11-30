package com.wmdb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.AiModelConfigDTO;
import com.wmdb.model.AiModelConfigDTO.ProviderDetail;
import com.wmdb.model.AiModelConfigDTO.TestConnectionRequest;
import com.wmdb.model.AiModelConfigDTO.TestConnectionResult;
import com.wmdb.security.OutboundUrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AI 大模型多提供商配置与健康诊断管理服务
 * <p>
 * 1. 统一接入 OutboundUrlValidator 进行 SSRF 防护并禁用重定向；
 * 2. 更新配置或连通性测试时，修改 endpoint 严禁沿用脱敏掩码 API Key；
 * 3. 不向客户端透传外部远端原始 HTTP 响应体；
 * 4. 复用 Spring 单例 ObjectMapper 与无重定向 RestTemplate。
 * </p>
 */
@Slf4j
@Service
public class AiConfigService {

    private final Map<String, ProviderDetail> providerStore = new ConcurrentHashMap<>();
    private volatile String activeProvider = "deepseek";
    private volatile boolean enabled = true;

    private final ObjectMapper objectMapper;
    private final OutboundUrlValidator outboundUrlValidator;
    private final RestTemplate sharedRestTemplate;

    public AiConfigService(ObjectMapper objectMapper, OutboundUrlValidator outboundUrlValidator) {
        this.objectMapper = objectMapper;
        this.outboundUrlValidator = outboundUrlValidator;
        this.sharedRestTemplate = new RestTemplate(OutboundUrlValidator.createNoRedirectRequestFactory(5000, 15000));
        initDefaultProviders();
    }

    private void initDefaultProviders() {
        providerStore.put("deepseek", ProviderDetail.builder()
                .providerId("deepseek").providerName("DeepSeek (深度求索)").icon("⚡")
                .endpoint("https://api.deepseek.com/chat/completions").model("deepseek-chat").apiKey("")
                .temperature(0.3).maxTokens(4096).timeoutSeconds(30)
                .presetModels(List.of("deepseek-chat", "deepseek-reasoner"))
                .officialWebsite("https://www.deepseek.com").apiKeyDocUrl("https://platform.deepseek.com/api_keys")
                .description("国产高性能推理与代码生成大模型 (DeepSeek-V3 / R1)。").isCustom(false).build());

        providerStore.put("qwen", ProviderDetail.builder()
                .providerId("qwen").providerName("通义千问 (Qwen / 阿里百炼)").icon("☁️")
                .endpoint("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions").model("qwen-plus").apiKey("")
                .temperature(0.3).maxTokens(4096).timeoutSeconds(30)
                .presetModels(List.of("qwen-plus", "qwen-max", "qwen-turbo", "qwen-coder-plus", "qwen2.5-coder-32b-instruct"))
                .officialWebsite("https://dashscope.aliyun.com").apiKeyDocUrl("https://dashscope.console.aliyun.com/apiKey")
                .description("阿里云官方大模型。").isCustom(false).build());

        providerStore.put("openai", ProviderDetail.builder()
                .providerId("openai").providerName("OpenAI (ChatGPT / GPT-4o)").icon("🌐")
                .endpoint("https://api.openai.com/v1/chat/completions").model("gpt-4o-mini").apiKey("")
                .temperature(0.3).maxTokens(4096).timeoutSeconds(30)
                .presetModels(List.of("gpt-4o", "gpt-4o-mini", "gpt-4-turbo", "gpt-3.5-turbo"))
                .officialWebsite("https://openai.com").apiKeyDocUrl("https://platform.openai.com/api-keys")
                .description("全球通用大模型标杆。").isCustom(false).build());

        providerStore.put("zhipu", ProviderDetail.builder()
                .providerId("zhipu").providerName("智谱清言 (GLM-4)").icon("🔮")
                .endpoint("https://open.bigmodel.cn/api/paas/v4/chat/completions").model("glm-4-flash").apiKey("")
                .temperature(0.3).maxTokens(4096).timeoutSeconds(30)
                .presetModels(List.of("glm-4-plus", "glm-4-air", "glm-4-flash", "glm-4"))
                .officialWebsite("https://open.bigmodel.cn").apiKeyDocUrl("https://open.bigmodel.cn/usercenter/apikeys")
                .description("清华系智谱 AI 开放平台。").isCustom(false).build());

        providerStore.put("moonshot", ProviderDetail.builder()
                .providerId("moonshot").providerName("Moonshot Kimi (月之暗面)").icon("🌙")
                .endpoint("https://api.moonshot.cn/v1/chat/completions").model("moonshot-v1-8k").apiKey("")
                .temperature(0.3).maxTokens(4096).timeoutSeconds(30)
                .presetModels(List.of("moonshot-v1-8k", "moonshot-v1-32k", "moonshot-v1-128k"))
                .officialWebsite("https://www.moonshot.cn").apiKeyDocUrl("https://platform.moonshot.cn/console/api-keys")
                .description("支持超长 Prompt 上下文。").isCustom(false).build());

        providerStore.put("baidu", ProviderDetail.builder()
                .providerId("baidu").providerName("百度千帆 (文心一言)").icon("🐻")
                .endpoint("https://qianfan.baidubce.com/v2/chat/completions").model("ernie-4.0-8k-latest").apiKey("")
                .temperature(0.3).maxTokens(4096).timeoutSeconds(30)
                .presetModels(List.of("ernie-4.0-8k-latest", "ernie-3.5-8k", "ernie-speed-128k"))
                .officialWebsite("https://cloud.baidu.com/product/wenxinworkshop").apiKeyDocUrl("https://console.bce.baidu.com/qianfan/ais/console/onlineActive")
                .description("百度文心大模型企业级平台。").isCustom(false).build());

        providerStore.put("ollama", ProviderDetail.builder()
                .providerId("ollama").providerName("Ollama (本地私有化部署)").icon("🦙")
                .endpoint("http://localhost:11434/v1/chat/completions").model("qwen2.5-coder:7b").apiKey("ollama-local")
                .temperature(0.3).maxTokens(4096).timeoutSeconds(45)
                .presetModels(List.of("qwen2.5-coder:7b", "deepseek-r1:7b", "deepseek-r1:14b", "llama3.1:8b", "codellama"))
                .officialWebsite("https://ollama.com").apiKeyDocUrl("https://ollama.com/download")
                .description("企业内网私有化本地部署。").isCustom(false).build());

        providerStore.put("custom", ProviderDetail.builder()
                .providerId("custom").providerName("自定义大模型 (OpenAI-Compatible)").icon("⚙️")
                .endpoint("https://api.your-custom-llm.com/v1/chat/completions").model("custom-llm").apiKey("")
                .temperature(0.3).maxTokens(4096).timeoutSeconds(30)
                .presetModels(List.of("custom-llm", "vllm-model", "azure-openai", "oneapi-proxy"))
                .officialWebsite("").apiKeyDocUrl("")
                .description("兼容 OpenAI 协议的私有网关。").isCustom(true).build());
    }

    public AiModelConfigDTO getConfig(boolean maskApiKey) {
        Map<String, ProviderDetail> copy = new LinkedHashMap<>();
        for (Map.Entry<String, ProviderDetail> entry : providerStore.entrySet()) {
            ProviderDetail d = entry.getValue();
            String key = d.getApiKey();
            boolean hasKey = key != null && !key.trim().isEmpty() && !"mock-api-key".equalsIgnoreCase(key.trim());
            String displayKey = (maskApiKey && hasKey) ? maskKey(key) : key;

            copy.put(entry.getKey(), ProviderDetail.builder()
                    .providerId(d.getProviderId()).providerName(d.getProviderName()).icon(d.getIcon())
                    .endpoint(d.getEndpoint()).model(d.getModel()).apiKey(displayKey).hasApiKey(hasKey)
                    .temperature(d.getTemperature()).maxTokens(d.getMaxTokens()).timeoutSeconds(d.getTimeoutSeconds())
                    .presetModels(d.getPresetModels()).officialWebsite(d.getOfficialWebsite())
                    .apiKeyDocUrl(d.getApiKeyDocUrl()).description(d.getDescription()).isCustom(d.getIsCustom())
                    .build());
        }
        return AiModelConfigDTO.builder().activeProvider(activeProvider).enabled(enabled).providers(copy).build();
    }

    public void updateConfig(AiModelConfigDTO newConfig) {
        if (newConfig == null) return;
        if (newConfig.getEnabled() != null) this.enabled = newConfig.getEnabled();
        if (newConfig.getActiveProvider() != null && !newConfig.getActiveProvider().trim().isEmpty()) {
            this.activeProvider = newConfig.getActiveProvider().trim();
        }

        if (newConfig.getProviders() != null) {
            for (Map.Entry<String, ProviderDetail> entry : newConfig.getProviders().entrySet()) {
                String pId = entry.getKey();
                ProviderDetail incoming = entry.getValue();
                if (incoming == null) continue;
                ProviderDetail existing = providerStore.get(pId);

                String incomingEndpoint = incoming.getEndpoint() != null ? incoming.getEndpoint().trim() : "";
                if (!incomingEndpoint.isEmpty()) {
                    // 仅当端点发生变化或为新增配置时强制校验 SSRF（避免未修改内置默认列表导致保存其他模型失败）
                    boolean endpointChanged = existing == null
                            || !normalizeEndpoint(incomingEndpoint).equalsIgnoreCase(normalizeEndpoint(existing.getEndpoint()));
                    if (endpointChanged) {
                        String ssrfErr = outboundUrlValidator.validateLlmEndpoint(incomingEndpoint, pId);
                        if (ssrfErr != null) {
                            throw new BusinessException("A0403", "AI 接口端点安全校验拦截 (" + pId + "): " + ssrfErr);
                        }
                    }
                }

                if (existing != null) {
                    boolean endpointChanged = !normalizeEndpoint(incomingEndpoint).equalsIgnoreCase(normalizeEndpoint(existing.getEndpoint()));
                    String finalKey = incoming.getApiKey();
                    boolean keyMaskedOrMissing = (finalKey == null || finalKey.contains("****"));
                    if (keyMaskedOrMissing) {
                        if (endpointChanged && existing.getApiKey() != null && !existing.getApiKey().trim().isEmpty()) {
                            throw new BusinessException("A0400", "修改 AI 接口端点 (" + pId + ") 后请重新输入完整 API Key，禁止复用脱敏密钥");
                        }
                        finalKey = existing.getApiKey();
                    }

                    existing.setEndpoint(incomingEndpoint);
                    existing.setModel(incoming.getModel());
                    existing.setApiKey(finalKey);
                    if (incoming.getTemperature() != null) existing.setTemperature(incoming.getTemperature());
                    if (incoming.getMaxTokens() != null) existing.setMaxTokens(incoming.getMaxTokens());
                    if (incoming.getTimeoutSeconds() != null) existing.setTimeoutSeconds(incoming.getTimeoutSeconds());
                } else {
                    if (!incomingEndpoint.isEmpty()) {
                        String ssrfErr = outboundUrlValidator.validateLlmEndpoint(incomingEndpoint, pId);
                        if (ssrfErr != null) {
                            throw new BusinessException("A0403", "AI 接口端点安全校验拦截 (" + pId + "): " + ssrfErr);
                        }
                    }
                    providerStore.put(pId, incoming);
                }
            }
        }
        log.info("AI 大模型配置更新完成，当前激活模型: {}", activeProvider);
    }

    public ProviderDetail getActiveProviderDetail() {
        ProviderDetail detail = providerStore.get(activeProvider);
        return detail != null ? detail : providerStore.get("deepseek");
    }

    public TestConnectionResult testConnection(TestConnectionRequest req) {
        long startTime = System.currentTimeMillis();
        if (req == null || req.getEndpoint() == null || req.getEndpoint().trim().isEmpty()) {
            return TestConnectionResult.builder()
                    .success(false).latencyMs(0L)
                    .message("测试失败: 接口端点 (Endpoint) 不能为空")
                    .errorDetails("请检查 API Endpoint 配置").build();
        }

        String endpoint = req.getEndpoint().trim();
        String model = (req.getModel() != null && !req.getModel().trim().isEmpty()) ? req.getModel().trim() : "gpt-3.5-turbo";

        String ssrfError = outboundUrlValidator.validateLlmEndpoint(endpoint, req.getProviderId());
        if (ssrfError != null) {
            return TestConnectionResult.builder()
                    .success(false).latencyMs(0L)
                    .message("测试失败: " + ssrfError)
                    .errorDetails("Endpoint rejected by SSRF guard").build();
        }

        String apiKey = req.getApiKey();
        if (apiKey != null && apiKey.contains("****")) {
            ProviderDetail exist = providerStore.get(req.getProviderId());
            if (exist != null && exist.getEndpoint() != null
                    && normalizeEndpoint(endpoint).equalsIgnoreCase(normalizeEndpoint(exist.getEndpoint()))) {
                apiKey = exist.getApiKey();
            } else {
                return TestConnectionResult.builder()
                        .success(false).latencyMs(0L)
                        .message("安全拦截: 修改接口端点后请重新输入完整 API Key，禁止复用脱敏密钥探测外部地址")
                        .errorDetails("Endpoint mismatch for masked API key").build();
            }
        }
        if (apiKey == null) apiKey = "";
        if ("ollama".equalsIgnoreCase(req.getProviderId()) && apiKey.trim().isEmpty()) {
            apiKey = "ollama-local";
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (!apiKey.trim().isEmpty()) {
            headers.setBearerAuth(apiKey.trim());
        }

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("model", model);
        requestBody.put("messages", List.of(
                Map.of("role", "system", "content", "你是一个 AI 连通性检测助手。"),
                Map.of("role", "user", "content", "请回复【WMDB_AI_PONG】。")
        ));
        requestBody.put("temperature", req.getTemperature() != null ? req.getTemperature() : 0.3);
        requestBody.put("max_tokens", req.getMaxTokens() != null ? Math.min(req.getMaxTokens(), 120) : 64);

        try {
            ResponseEntity<String> response = sharedRestTemplate.postForEntity(endpoint, new HttpEntity<>(requestBody, headers), String.class);
            long latency = System.currentTimeMillis() - startTime;

            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                JsonNode root = objectMapper.readTree(response.getBody());
                JsonNode choices = root.path("choices");
                if (choices.isArray() && !choices.isEmpty()) {
                    String reply = choices.get(0).path("message").path("content").asText("");
                    return TestConnectionResult.builder()
                            .success(true).latencyMs(latency).model(model)
                            .responseText(reply.trim())
                            .message("AI 模型接口连通性测试通过！响应延迟 " + latency + "ms").build();
                }
                // 绝不透传非标准远端响应体，防止全回显 SSRF
                return TestConnectionResult.builder()
                        .success(false).latencyMs(latency)
                        .message("目标端点未返回兼容 OpenAI 的标准响应格式")
                        .errorDetails("Non-OpenAI response schema").build();
            } else {
                return TestConnectionResult.builder()
                        .success(false).latencyMs(latency)
                        .message("测试异常: 服务端返回 HTTP " + response.getStatusCode().value())
                        .errorDetails("HTTP " + response.getStatusCode().value()).build();
            }
        } catch (HttpClientErrorException e) {
            int status = e.getStatusCode().value();
            String tip = switch (status) {
                case 401 -> "认证失败 (401)：API Key 无效、已过期或未填写。";
                case 403 -> "拒绝访问 (403)：当前账号权限不足或触发访问限制。";
                case 404 -> "端点不存在 (404)：请检查 Endpoint URL 路径是否正确。";
                case 429 -> "超出配额或限流 (429)：当前模型调用频次超限或额度不足。";
                default -> "客户端错误 (HTTP " + status + ")";
            };
            return TestConnectionResult.builder()
                    .success(false).latencyMs(System.currentTimeMillis() - startTime)
                    .message(tip).errorDetails("HTTP " + status).build();
        } catch (HttpServerErrorException e) {
            return TestConnectionResult.builder()
                    .success(false).latencyMs(System.currentTimeMillis() - startTime)
                    .message("大模型服务端内部错误 (HTTP " + e.getStatusCode().value() + ")，请稍后重试。")
                    .errorDetails("HTTP " + e.getStatusCode().value()).build();
        } catch (ResourceAccessException e) {
            return TestConnectionResult.builder()
                    .success(false).latencyMs(System.currentTimeMillis() - startTime)
                    .message("网络连接失败或超时，请检查大模型端点网络可达性。")
                    .errorDetails("Network unreachable or timeout").build();
        } catch (Exception e) {
            log.warn("AI testConnection failed: {}", e.getMessage());
            return TestConnectionResult.builder()
                    .success(false).latencyMs(System.currentTimeMillis() - startTime)
                    .message("连通性测试失败，请核对配置参数")
                    .errorDetails("Connection test error").build();
        }
    }

    private static String normalizeEndpoint(String endpoint) {
        if (endpoint == null) return "";
        String t = endpoint.trim();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static String maskKey(String key) {
        if (key == null || key.length() <= 8) return "sk-****";
        return key.substring(0, 4) + "****" + key.substring(key.length() - 4);
    }
}
