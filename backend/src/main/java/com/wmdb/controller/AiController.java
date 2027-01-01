package com.wmdb.controller;

import com.wmdb.license.LicenseFeature;
import com.wmdb.license.RequiresFeature;
import com.wmdb.common.Result;
import com.wmdb.model.AiModelConfigDTO;
import com.wmdb.model.AiModelConfigDTO.TestConnectionRequest;
import com.wmdb.model.AiModelConfigDTO.TestConnectionResult;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.AiAgentService;
import com.wmdb.service.AiConfigService;
import com.wmdb.service.AiQuotaService;
import com.wmdb.service.AiSchemaContextService;
import com.wmdb.service.AiService;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * AI 控制器
 * <p>
 * 对外暴露 AI 模型多提供商配置、在线连通性自检以及 Text2SQL、SQL 审查、优化、重写与执行计划解释。
 * </p>
 *
 * @author wm
 * @date 2023-10-25
 */
@Tag(name = "AI 智能分析与模型配置", description = "提供大模型多提供商配置、连通性探测自检与 Text2SQL、SQL 智能调优等功能")
@RestController
@RequestMapping("/api/v1/ai")
public class AiController {

    private final AiService aiService;
    private final AiConfigService aiConfigService;
    private final PrivilegeGuard privilegeGuard;

    @Autowired(required = false)
    private AiQuotaService aiQuotaService;

    @Autowired(required = false)
    private AiSchemaContextService aiSchemaContextService;

    @Autowired(required = false)
    private AiAgentService aiAgentService;

    @Operation(summary = "查询当前用户今日 AI 调用配额与剩余次数 (F9)")
    @GetMapping("/quota")
    public Result<Map<String, Object>> getQuota() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        if (aiQuotaService == null) {
            return Result.success(Map.of("usedToday", 0, "dailyLimit", 50, "remaining", 50));
        }
        return Result.success(aiQuotaService.getQuotaStatus(user));
    }

    public AiController(AiService aiService, AiConfigService aiConfigService, PrivilegeGuard privilegeGuard) {
        this.aiService = aiService;
        this.aiConfigService = aiConfigService;
        this.privilegeGuard = privilegeGuard;
    }

    /**
     * 获取全量 AI 模型配置
     */
    @Operation(summary = "获取全量 AI 模型配置 (包含 API Key 脱敏)")
    @GetMapping("/config")
    public Result<AiModelConfigDTO> getAiConfig() {
        privilegeGuard.requireAdminOrDba();
        return Result.success(aiConfigService.getConfig(true));
    }

    /**
     * 保存/更新 AI 模型配置
     */
    @Operation(summary = "保存/更新 AI 模型配置与切换激活模型")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    @PostMapping("/config")
    public Result<Void> updateAiConfig(@RequestBody AiModelConfigDTO config) {
        privilegeGuard.requireAdminOrDba();
        aiConfigService.updateConfig(config);
        return Result.success(null);
    }

    /**
     * 实时连通性探测与自检
     */
    @Operation(summary = "实时探测测试大模型接口连通性与 API Key 有效性")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    @PostMapping("/test-connection")
    public Result<TestConnectionResult> testConnection(@RequestBody TestConnectionRequest request) {
        privilegeGuard.requireAdminOrDba();
        return Result.success(aiConfigService.testConnection(request));
    }

    /**
     * 快速 AI 体验沙箱对话
     */
    @Operation(summary = "AI 快速体验沙箱对话测试")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    @PostMapping("/chat")
    public Result<String> chat(@RequestBody Map<String, String> body) {
        consumeQuotaIfAvailable();
        String prompt = body.getOrDefault("prompt", "你好，请介绍一下你自己。");
        String systemPrompt = body.getOrDefault("systemPrompt", "你是一位精通企业级数据库架构与 SQL 调优的高级专家。");
        return Result.success(aiService.callLlm(systemPrompt, prompt));
    }

    /**
     * Text2SQL (支持 F9 权限内真实表结构上下文感知)
     */
    @Operation(summary = "自然语言转换为 SQL")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    @PostMapping("/text2sql")
    public Result<Map<String, Object>> textToSql(@RequestBody Text2SqlRequest request) {
        SysUser user = consumeQuotaIfAvailable();
        String schemaCtx = loadSchemaContext(user, request.getInstanceId(), request.getDbName(), request.getTables());
        return Result.success(aiService.textToSql(request.getPrompt(), request.getDbType(), schemaCtx));
    }

    /**
     * SQL 智能优化建议
     */
    @Operation(summary = "SQL 性能诊断与优化建议")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    @PostMapping("/optimize")
    public Result<String> optimizeSql(@RequestBody OptimizeRequest request) {
        SysUser user = consumeQuotaIfAvailable();
        String schemaCtx = loadSchemaContext(user, request.getInstanceId(), request.getDbName(), request.getTables());
        return Result.success(aiService.optimizeSql(request.getSql(), schemaCtx));
    }

    /**
     * SQL 解释
     */
    @Operation(summary = "SQL 语义与执行逻辑通俗解释")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    @PostMapping("/explain")
    public Result<String> explainSql(@RequestBody OptimizeRequest request) {
        SysUser user = consumeQuotaIfAvailable();
        String schemaCtx = loadSchemaContext(user, request.getInstanceId(), request.getDbName(), request.getTables());
        return Result.success(aiService.explainSql(request.getSql(), schemaCtx));
    }

    /**
     * SQL 重写
     */
    @Operation(summary = "SQL 高性能等价重写")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    @PostMapping("/rewrite")
    public Result<String> rewriteSql(@RequestBody OptimizeRequest request) {
        SysUser user = consumeQuotaIfAvailable();
        String schemaCtx = loadSchemaContext(user, request.getInstanceId(), request.getDbName(), request.getTables());
        return Result.success(aiService.rewriteSql(request.getSql(), schemaCtx));
    }

    /**
     * SQL 风险分析
     */
    @Operation(summary = "SQL 安全与风险审计分析")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    @PostMapping("/risk")
    public Result<String> riskAnalyzeSql(@RequestBody OptimizeRequest request) {
        SysUser user = consumeQuotaIfAvailable();
        String schemaCtx = loadSchemaContext(user, request.getInstanceId(), request.getDbName(), request.getTables());
        return Result.success(aiService.riskAnalyzeSql(request.getSql(), schemaCtx));
    }

    /**
     * 执行计划解释
     */
    @Operation(summary = "执行计划 (EXPLAIN) 逐行解析与瓶颈诊断")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    @PostMapping("/explain-plan")
    public Result<String> explainExecutionPlan(@RequestBody OptimizeRequest request) {
        consumeQuotaIfAvailable();
        return Result.success(aiService.explainExecutionPlan(request.getSql()));
    }

    /**
     * AI DBA Agent 只读工具链自主根因诊断（RCA）
     */
    @Operation(summary = "AI DBA Agent 根因分析（串联慢查询、锁阻塞树、表索引元数据与只读 EXPLAIN 生成证据链与优化方案）")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    @PostMapping("/agent/diagnose")
    public Result<Map<String, Object>> diagnoseWithAgent(@RequestBody AgentDiagnoseRequest request) {
        SysUser user = consumeQuotaIfAvailable();
        AiAgentService agent = aiAgentService != null ? aiAgentService : new AiAgentService();
        AiAgentService.DiagnoseRequest diagnoseReq = AiAgentService.DiagnoseRequest.builder()
                .instanceId(request != null ? request.getInstanceId() : null)
                .dbName(request != null ? request.getDbName() : null)
                .sql(request != null ? request.getSql() : null)
                .question(request != null ? request.getQuestion() : null)
                .includeLlmSynthesis(request != null ? request.getIncludeLlmSynthesis() : Boolean.TRUE)
                .slowQueryLimit(request != null ? request.getSlowQueryLimit() : null)
                .build();
        return Result.success(agent.diagnose(user, diagnoseReq));
    }

    private SysUser consumeQuotaIfAvailable() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        if (aiQuotaService != null) {
            aiQuotaService.consumeOrThrow(user);
        }
        return user;
    }

    private String loadSchemaContext(SysUser user, Long instanceId, String dbName, List<String> tables) {
        if (aiSchemaContextService == null || instanceId == null || dbName == null || dbName.isBlank()) {
            return "";
        }
        return aiSchemaContextService.loadPermittedSchemaContext(user, instanceId, dbName, tables);
    }

    @Data
    public static class Text2SqlRequest {
        private String prompt;
        private String dbType;
        private Long instanceId;
        private String dbName;
        private List<String> tables;
    }

    @Data
    public static class OptimizeRequest {
        private String sql;
        private Long instanceId;
        private String dbName;
        private List<String> tables;
    }

    @Data
    public static class AgentDiagnoseRequest {
        private Long instanceId;
        private String dbName;
        private String sql;
        private String question;
        private Boolean includeLlmSynthesis;
        private Integer slowQueryLimit;
    }
}
