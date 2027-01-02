package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.PiiDiscoveryFinding;
import com.wmdb.model.SqlUnitTestCase;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.AshAndIndexSimulatorService;
import com.wmdb.service.PiiDiscoveryAndCatalogService;
import com.wmdb.service.PostgresLogicalDecodingParser;
import com.wmdb.service.ShardFederationService;
import com.wmdb.service.StorageBloatAdvisorService;
import com.wmdb.service.WebhookAndGraphqlApiService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * V17 全域旗舰企业治理与分布式分片控制中心控制器
 * <p>
 * 统一挂载 {@code /api/v1/omni-gov}，提供：
 * 1. 逻辑分片广播聚合查询与多波次金丝雀 DDL 发布控制；
 * 2. ASH 活跃会话等待时间轴、假想/不可见索引压测模拟与磁盘耗尽线性回归预测；
 * 3. PostgreSQL 逻辑复制二进制解码与跨引擎统一反向补偿闪回 SQL 生成；
 * 4. 全库 PII 敏感列零明文自动探查、一键绑定脱敏规则、多角色脱敏同屏沙盒预演与离线交互式数据字典；
 * 5. 动态过滤 / 只读 GraphQL 受控脱敏 Data API 与 HMAC 签名出站事件 Webhook 及死信重放；
 * 6. 事务自动回滚沙盒 SQL 单元测试与 CI 标准 SARIF 2.1.0 / JUnit XML 报告导出。
 * </p>
 */
@Tag(name = "全域旗舰企业治理与分布式分片中心", description = "逻辑分片、ASH 与假想索引、PG 逻辑闪回、PII 自动探查、数据字典、GraphQL Data API、Webhook 与 SQL 单元测试 CI")
@RestController
@RequestMapping("/api/v1/omni-gov")
@RequiredArgsConstructor
public class OmniEnterpriseFlagshipController {

    private final ShardFederationService shardFederationService;
    private final AshAndIndexSimulatorService ashAndIndexSimulatorService;
    private final StorageBloatAdvisorService storageBloatAdvisorService;
    private final PostgresLogicalDecodingParser postgresLogicalDecodingParser;
    private final PiiDiscoveryAndCatalogService piiDiscoveryAndCatalogService;
    private final WebhookAndGraphqlApiService webhookAndGraphqlApiService;
    private final PrivilegeGuard privilegeGuard;

    // ==================== 1. 逻辑分片广播查询与金丝雀波次发布 ====================

    @Operation(summary = "查询逻辑分片组拓扑列表")
    @GetMapping("/shards/groups")
    public Result<List<Map<String, Object>>> listShardGroups(
            @RequestParam(value = "includeDisabled", required = false) Boolean includeDisabled) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(shardFederationService.listShardGroups(user, includeDisabled));
    }

    @Operation(summary = "新建或更新逻辑分片组拓扑配置")
    @PostMapping("/shards/groups")
    public Result<Map<String, Object>> saveShardGroup(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(shardFederationService.saveShardGroup(user, safeMap(body)));
    }

    @Operation(summary = "删除指定逻辑分片组（查询参数或请求体）")
    @DeleteMapping("/shards/groups")
    public Result<Map<String, Object>> deleteShardGroup(
            @RequestParam(value = "id", required = false) Long id,
            @RequestParam(value = "groupId", required = false) Long groupId,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Long targetId = id != null ? id : (groupId != null ? groupId : parseLong(safeMap(body).get("id")));
        if (targetId == null) {
            throw new BusinessException("A0400", "必须指定待删除的逻辑分片组 ID");
        }
        return Result.success(shardFederationService.deleteShardGroup(user, targetId));
    }

    @Operation(summary = "删除指定逻辑分片组（路径变量）")
    @DeleteMapping("/shards/groups/{id:\\d+}")
    public Result<Map<String, Object>> deleteShardGroupByPath(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(shardFederationService.deleteShardGroup(user, id));
    }

    @Operation(summary = "在逻辑分片组上执行并行只读广播聚合查询（自动注入 _shard_id 与动态脱敏）")
    @PostMapping("/shards/groups/{id:\\d+}/query")
    public Result<Map<String, Object>> queryShardGroup(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(shardFederationService.executeBroadcastQuery(user, id, safeMap(body)));
    }

    @Operation(summary = "在逻辑分片组上启动多阶段金丝雀波次 DDL 变更")
    @PostMapping("/shards/groups/{id:\\d+}/rollout")
    public Result<Map<String, Object>> rolloutShardGroup(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(shardFederationService.executeShardWaveRollout(user, id, safeMap(body)));
    }

    @Operation(summary = "控制逻辑分片组发布波次（PAUSE / RESUME / ABORT）")
    @PostMapping("/shards/groups/{id:\\d+}/rollout/control")
    public Result<Map<String, Object>> controlShardRollout(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(shardFederationService.controlShardRolloutWave(user, id, safeMap(body)));
    }

    // ==================== 2. ASH 活跃会话等待时间轴、假想索引压测与容量预测 ====================

    @Operation(summary = "查询目标实例 ASH 活跃会话等待时间轴堆叠分布与根阻塞会话")
    @GetMapping("/ash/timeline")
    public Result<Map<String, Object>> getAshTimeline(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "minutes", required = false) Integer minutes) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(ashAndIndexSimulatorService.getAshTimeline(user, instanceId, minutes));
    }

    @Operation(summary = "立即触发一次目标实例实时活跃会话等待采样")
    @PostMapping("/ash/sample")
    public Result<Map<String, Object>> captureAshSample(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(ashAndIndexSimulatorService.captureAshSample(user, safeMap(body)));
    }

    @Operation(summary = "查询目标实例假想索引与不可见索引实验历史列表")
    @GetMapping({"/index-whatif/simulate", "/index-whatif/experiments"})
    public Result<List<Map<String, Object>>> listIndexWhatIfExperiments(
            @RequestParam(value = "instanceId", required = false) Long instanceId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(ashAndIndexSimulatorService.listIndexExperiments(user, instanceId));
    }

    @Operation(summary = "执行零物理落地假想索引 What-If 代价压测模拟")
    @PostMapping("/index-whatif/simulate")
    public Result<Map<String, Object>> simulateHypotheticalIndex(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(ashAndIndexSimulatorService.simulateHypotheticalIndex(user, safeMap(body)));
    }

    @Operation(summary = "生成或执行不可见索引（INVISIBLE / VISIBLE）金丝雀切换")
    @PostMapping("/index-whatif/invisible-canary")
    public Result<Map<String, Object>> toggleInvisibleIndexCanary(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(ashAndIndexSimulatorService.toggleInvisibleIndexCanary(user, safeMap(body)));
    }

    @Operation(summary = "执行最小二乘磁盘耗尽天数预测与最左前缀冗余索引识别")
    @PostMapping("/storage/forecast-and-redundant")
    public Result<Map<String, Object>> forecastStorageAndRedundant(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(storageBloatAdvisorService.analyzeForecastAndRedundantIndexes(user, safeMap(body)));
    }

    // ==================== 3. PG 逻辑复制二进制解码与跨引擎统一反向补偿闪回 ====================

    @Operation(summary = "解析 PostgreSQL pgoutput 二进制消息或 wal2json 逻辑变更事件")
    @PostMapping("/flashback/decode-pg-logical")
    public Result<Map<String, Object>> decodePgLogical(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(postgresLogicalDecodingParser.decodeLogicalPayload(user, safeMap(body)));
    }

    @Operation(summary = "基于逻辑变更事件生成统一反向补偿闪回 Undo SQL")
    @PostMapping("/flashback/generate-undo")
    public Result<Map<String, Object>> generateFlashbackUndo(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(postgresLogicalDecodingParser.generateUnifiedFlashbackUndo(user, safeMap(body)));
    }

    // ==================== 4. 全库 PII 敏感列探查、多角色脱敏沙盒预演与数据字典导出 ====================

    @Operation(summary = "查询全库 PII 敏感隐私字段自动探查发现清单")
    @GetMapping("/pii-scan/findings")
    public Result<List<PiiDiscoveryFinding>> listPiiFindings(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "dbName", required = false) String dbName,
            @RequestParam(value = "status", required = false) String status) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(piiDiscoveryAndCatalogService.listPiiFindings(user, instanceId, dbName, status));
    }

    @Operation(summary = "运行全库 PII 敏感列零明文自动探查（有界 <= 50 行校验码识别）")
    @PostMapping("/pii-scan/run")
    public Result<Map<String, Object>> runPiiScan(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> m = safeMap(body);
        return Result.success(piiDiscoveryAndCatalogService.scanInstancePiiColumns(
                user,
                parseLong(m.get("instanceId")),
                str(m.get("dbName")),
                parseInt(m.get("sampleLimit"))));
    }

    @Operation(summary = "将选中的 PII 探查发现记录批量一键绑定为正式动态脱敏规则")
    @PostMapping("/pii-scan/bind-rules")
    public Result<Map<String, Object>> bindPiiRules(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> m = safeMap(body);
        Object rawIds = m.get("findingIds") != null ? m.get("findingIds") : m.get("ids");
        return Result.success(piiDiscoveryAndCatalogService.batchBindPiiRules(user, parseLongList(rawIds)));
    }

    @Operation(summary = "多角色脱敏沙盒同屏预演（评估 SqlMaskingResolver 与字段血缘继承脱敏级别）")
    @PostMapping("/mask-preview")
    public Result<Map<String, Object>> previewRoleMasking(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> m = safeMap(body);
        String roleCode = str(m.get("simulateRoleCode"));
        if (roleCode.isEmpty()) {
            roleCode = str(m.get("roleCode"));
        }
        return Result.success(piiDiscoveryAndCatalogService.previewRoleMaskingDryRun(
                user,
                parseLong(m.get("instanceId")),
                str(m.get("dbName")),
                str(m.get("sql")),
                roleCode));
    }

    @Operation(summary = "导出单文件离线可检索 HTML（含内联 SVG ER 图）或 Markdown 数据库数据字典")
    @PostMapping("/data-dictionary/export")
    public Result<Map<String, Object>> exportDataDictionary(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> m = safeMap(body);
        return Result.success(piiDiscoveryAndCatalogService.exportDatabaseDictionary(
                user,
                parseLong(m.get("instanceId")),
                str(m.get("dbName")),
                str(m.get("format"))));
    }

    // ==================== 5. 动态过滤 Data API 与只读 GraphQL 数据网关 ====================

    @Operation(summary = "对已发布受控脱敏 Data API 执行白名单字段投影与参数化动态过滤查询")
    @PostMapping("/data-apis/{slug}/query")
    public Result<Map<String, Object>> queryDataApiDynamic(
            @PathVariable("slug") String slug,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Pacer-Api-Token", required = false) String apiTokenHeader,
            @RequestHeader(value = "Authorization", required = false) String authorizationHeader,
            HttpServletRequest request) {
        Map<String, Object> m = safeMap(body);
        String scopeToken = extractScopeToken(apiTokenHeader, str(m.get("scopeToken")), authorizationHeader);
        return Result.success(webhookAndGraphqlApiService.queryPublishedDataApiDynamic(
                slug, scopeToken, resolveClientIp(request), m));
    }

    @Operation(summary = "通过轻量只读 GraphQL 语法调用已发布受控脱敏 Data API")
    @PostMapping("/data-apis/graphql")
    public Result<Map<String, Object>> executeDataApiGraphql(
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Pacer-Api-Token", required = false) String apiTokenHeader,
            @RequestHeader(value = "Authorization", required = false) String authorizationHeader,
            HttpServletRequest request) {
        Map<String, Object> m = safeMap(body);
        String scopeToken = extractScopeToken(apiTokenHeader, str(m.get("scopeToken")), authorizationHeader);
        String gql = m.get("query") != null ? String.valueOf(m.get("query"))
                : (m.get("graphqlQuery") != null ? String.valueOf(m.get("graphqlQuery")) : "");
        @SuppressWarnings("unchecked")
        Map<String, Object> variables = (m.get("variables") instanceof Map<?, ?> vm)
                ? (Map<String, Object>) vm
                : Collections.emptyMap();
        return Result.success(webhookAndGraphqlApiService.executePublishedDataApiGraphql(
                scopeToken, resolveClientIp(request), gql, variables));
    }

    // ==================== 6. 出站事件 Webhook 订阅、测试投递与死信重放 ====================

    @Operation(summary = "查询出站治理事件 Webhook 订阅列表")
    @GetMapping("/webhooks")
    public Result<List<Map<String, Object>>> listWebhooks(
            @RequestParam(value = "includeDisabled", required = false) Boolean includeDisabled) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(webhookAndGraphqlApiService.listWebhooks(user, includeDisabled));
    }

    @Operation(summary = "新建或编辑出站事件 Webhook 订阅（强制 SSRF 校验与密文存储 HMAC 密钥）")
    @PostMapping("/webhooks")
    public Result<Map<String, Object>> saveWebhook(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(webhookAndGraphqlApiService.saveWebhook(user, safeMap(body)));
    }

    @Operation(summary = "删除出站事件 Webhook 订阅（查询参数或请求体）")
    @DeleteMapping("/webhooks")
    public Result<Map<String, Object>> deleteWebhook(
            @RequestParam(value = "id", required = false) Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Long targetId = id != null ? id : parseLong(safeMap(body).get("id"));
        if (targetId == null) {
            throw new BusinessException("A0400", "必须指定待删除的 Webhook ID");
        }
        return Result.success(webhookAndGraphqlApiService.deleteWebhook(user, targetId));
    }

    @Operation(summary = "删除出站事件 Webhook 订阅（路径变量）")
    @DeleteMapping("/webhooks/{id:\\d+}")
    public Result<Map<String, Object>> deleteWebhookByPath(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(webhookAndGraphqlApiService.deleteWebhook(user, id));
    }

    @Operation(summary = "向指定 Webhook 发送带 HMAC-SHA256 签名的连通性测试事件")
    @PostMapping("/webhooks/{id:\\d+}/test")
    public Result<Map<String, Object>> testWebhook(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(webhookAndGraphqlApiService.testWebhook(user, id, safeMap(body)));
    }

    @Operation(summary = "重放指定 Webhook 最近一次失败的死信载荷")
    @PostMapping("/webhooks/{id:\\d+}/replay-dead-letter")
    public Result<Map<String, Object>> replayWebhookDeadLetter(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(webhookAndGraphqlApiService.replayDeadLetter(user, id));
    }

    // ==================== 7. 事务回滚沙盒 SQL 单元测试与 SARIF 2.1.0 / JUnit XML CI ====================

    @Operation(summary = "查询事务自动回滚 SQL 单元测试用例列表")
    @GetMapping("/sql-tests")
    public Result<List<SqlUnitTestCase>> listSqlUnitTests(
            @RequestParam(value = "suiteName", required = false) String suiteName,
            @RequestParam(value = "instanceId", required = false) Long instanceId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(webhookAndGraphqlApiService.listSqlUnitTests(user, suiteName, instanceId));
    }

    @Operation(summary = "新建或编辑事务自动回滚 SQL 单元测试用例")
    @PostMapping("/sql-tests")
    public Result<SqlUnitTestCase> saveSqlUnitTest(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(webhookAndGraphqlApiService.saveSqlUnitTest(user, safeMap(body)));
    }

    @Operation(summary = "在强制事务回滚沙盒中批量执行 SQL 单元测试套件")
    @PostMapping("/sql-tests/run")
    public Result<Map<String, Object>> runSqlUnitTestSuite(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> m = safeMap(body);
        return Result.success(webhookAndGraphqlApiService.runSqlUnitTestSuite(
                user,
                str(m.get("suiteName")),
                parseLong(m.get("instanceId"))));
    }

    @Operation(summary = "导出符合 OASIS 标准的 SARIF 2.1.0 静态 SQL 审核报告")
    @PostMapping("/ci/lint-sarif")
    public Result<Map<String, Object>> exportLintSarif(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> m = safeMap(body);
        return Result.success(webhookAndGraphqlApiService.exportLintSarif210(
                user,
                str(m.get("sql")),
                str(m.get("dbType")),
                str(m.get("sourceUri"))));
    }

    @Operation(summary = "导出指定套件的标准 JUnit XML 测试结果报告")
    @GetMapping("/ci/junit-xml")
    public Result<Map<String, Object>> exportJunitXml(
            @RequestParam(value = "suiteName", required = false) String suiteName) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String xml = webhookAndGraphqlApiService.exportUnitTestsJunitXml(user, suiteName);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("suiteName", (suiteName != null && !suiteName.isBlank()) ? suiteName.trim() : "pacer-sql-unit-tests");
        data.put("junitXml", xml);
        data.put("xml", xml);
        return Result.success(data);
    }

    // ==================== 参数与请求头辅助方法 ====================

    private static Map<String, Object> safeMap(Map<String, Object> body) {
        return body != null ? body : Collections.emptyMap();
    }

    private static String extractScopeToken(String apiTokenHeader, String bodyScopeToken, String authorizationHeader) {
        if (apiTokenHeader != null && !apiTokenHeader.isBlank()) {
            return apiTokenHeader.trim();
        }
        if (bodyScopeToken != null && !bodyScopeToken.isBlank()) {
            return bodyScopeToken.trim();
        }
        if (authorizationHeader != null && authorizationHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authorizationHeader.substring(7).trim();
        }
        return "";
    }

    private static String resolveClientIp(HttpServletRequest request) {
        if (request == null) return "";
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        String xReal = request.getHeader("X-Real-IP");
        if (xReal != null && !xReal.isBlank()) {
            return xReal.trim();
        }
        return request.getRemoteAddr() != null ? request.getRemoteAddr() : "";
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

    private static Integer parseInt(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new BusinessException("A0400", "参数整数格式非法：" + s);
        }
    }

    private static List<Long> parseLongList(Object raw) {
        if (raw == null) return Collections.emptyList();
        List<Long> out = new ArrayList<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                Long id = parseLong(item);
                if (id != null) out.add(id);
            }
        }
        return out;
    }
}
