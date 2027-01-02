package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.NextGenGovernanceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * V16 新一代企业级数据治理与数据服务控制器
 * <p>
 * 提供字段级血缘与爆炸半径、低代码受控脱敏 Data API、数据库内核参数对比与基线体检、
 * SQL 数据质量断言套件、外键闭包一致脱敏子集导出、多人实时协作排障房间及移动端离线推送网关。
 * </p>
 */
@Tag(name = "新一代企业级数据治理与数据服务中心", description = "字段级血缘、低代码 Data API、内核参数基线、质量断言、一致脱敏子集、实时协作房间与移动离线推送")
@RestController
@RequestMapping("/api/v1/nextgen-gov")
@RequiredArgsConstructor
public class NextGenGovernanceController {

    private final NextGenGovernanceService service;
    private final PrivilegeGuard privilegeGuard;

    // ==================== 1. 字段级数据血缘与变更爆炸半径 ====================

    @Operation(summary = "解析 SQL 或扫描资产提取字段级数据血缘与继承脱敏级别")
    @PostMapping("/lineage/analyze-sql")
    public Result<Map<String, Object>> analyzeSqlLineage(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.analyzeColumnLineage(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "查询字段级数据血缘图谱")
    @GetMapping("/lineage/graph")
    public Result<Map<String, Object>> getColumnLineageGraph(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "dbName", required = false) String dbName,
            @RequestParam(value = "tableName", required = false) String tableName,
            @RequestParam(value = "columnName", required = false) String columnName,
            @RequestParam(value = "targetType", required = false) String targetType) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.getColumnLineageGraph(user, instanceId, dbName, tableName, columnName, targetType));
    }

    @Operation(summary = "评估 ALTER TABLE DROP/MODIFY/CHANGE COLUMN 的下游精准爆炸半径")
    @PostMapping("/lineage/impact-radius")
    public Result<Map<String, Object>> evaluateImpactRadius(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.evaluateColumnImpactRadius(user, body != null ? body : Collections.emptyMap()));
    }

    // ==================== 2. 低代码受控脱敏 Data API ====================

    @Operation(summary = "查询已发布的低代码受控脱敏数据服务 API 列表")
    @GetMapping("/data-apis")
    public Result<List<Map<String, Object>>> listDataApis(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "includeDisabled", required = false) Boolean includeDisabled) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.listPublishedDataApis(user, instanceId, includeDisabled));
    }

    @Operation(summary = "发布或更新低代码受控脱敏数据服务 API")
    @PostMapping("/data-apis")
    public Result<Map<String, Object>> saveDataApi(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        return Result.success(service.savePublishedDataApi(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "轮换数据服务 API 的 Scope Token")
    @PostMapping("/data-apis/{id:\\d+}/rotate-token")
    public Result<Map<String, Object>> rotateDataApiToken(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        return Result.success(service.rotateDataApiToken(user, id));
    }

    @Operation(summary = "通过 GET 调用已发布的受控脱敏数据服务 API")
    @GetMapping("/data-apis/invoke/{pathSlug}")
    public Result<Map<String, Object>> invokeDataApiGet(
            @PathVariable("pathSlug") String pathSlug,
            @RequestParam(required = false) Map<String, String> queryParams,
            @RequestHeader(value = "X-Pacer-Api-Token", required = false) String apiTokenHeader,
            @RequestHeader(value = "Authorization", required = false) String authorizationHeader,
            HttpServletRequest request) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (queryParams != null) {
            params.putAll(queryParams);
        }
        String token = extractScopeToken(apiTokenHeader, authorizationHeader);
        return Result.success(service.invokePublishedDataApi(
                pathSlug, token, params, resolveClientIp(request), tryResolveCurrentUser()));
    }

    @Operation(summary = "通过 POST 调用已发布的受控脱敏数据服务 API")
    @PostMapping("/data-apis/invoke/{pathSlug}")
    public Result<Map<String, Object>> invokeDataApiPost(
            @PathVariable("pathSlug") String pathSlug,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestParam(required = false) Map<String, String> queryParams,
            @RequestHeader(value = "X-Pacer-Api-Token", required = false) String apiTokenHeader,
            @RequestHeader(value = "Authorization", required = false) String authorizationHeader,
            HttpServletRequest request) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (queryParams != null) {
            params.putAll(queryParams);
        }
        if (body != null) {
            if (body.get("params") instanceof Map<?, ?> nested) {
                nested.forEach((k, v) -> params.put(String.valueOf(k), v));
            } else {
                params.putAll(body);
            }
        }
        String token = extractScopeToken(apiTokenHeader, authorizationHeader);
        return Result.success(service.invokePublishedDataApi(
                pathSlug, token, params, resolveClientIp(request), tryResolveCurrentUser()));
    }

    @Operation(summary = "导出指定数据服务 API 的标准 OpenAPI 3.0 JSON 规范")
    @GetMapping("/data-apis/{id:\\d+}/openapi-spec")
    public Result<Map<String, Object>> getDataApiOpenApiSpec(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.generateDataApiOpenApiSpec(user, id));
    }

    // ==================== 3. 数据库内核参数对比与 CIS/高并发基线体检 ====================

    @Operation(summary = "实时采集数据库内核参数并执行 CIS 安全与高并发基线体检")
    @PostMapping("/db-params/capture")
    public Result<Map<String, Object>> captureDbParams(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.captureDbParamsSnapshot(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "查询已采集的数据库内核参数基线快照列表")
    @GetMapping("/db-params/snapshots")
    public Result<List<Map<String, Object>>> listDbParamSnapshots(
            @RequestParam(value = "instanceId", required = false) Long instanceId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.listDbParamSnapshots(user, instanceId));
    }

    @Operation(summary = "并排对比两个实例或快照的内核参数分类差异与基线偏离")
    @PostMapping("/db-params/compare")
    public Result<Map<String, Object>> compareDbParams(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.compareDbParams(user, body != null ? body : Collections.emptyMap()));
    }

    // ==================== 4. SQL 数据质量断言与变更后不变量套件 ====================

    @Operation(summary = "查询 SQL 数据质量断言规则列表")
    @GetMapping("/quality-assertions")
    public Result<List<Map<String, Object>>> listQualityAssertions(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "suiteName", required = false) String suiteName,
            @RequestParam(value = "onlyTicketBound", required = false) Boolean onlyTicketBound) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.listQualityAssertions(user, instanceId, suiteName, onlyTicketBound));
    }

    @Operation(summary = "新建或编辑 SQL 数据质量断言规则")
    @PostMapping("/quality-assertions")
    public Result<Map<String, Object>> saveQualityAssertion(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.saveQualityAssertion(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "执行 SQL 数据质量断言套件并评估 BLOCKER 阻断门禁")
    @PostMapping("/quality-assertions/run-suite")
    public Result<Map<String, Object>> runQualityAssertionSuite(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.runQualityAssertionSuite(user, body != null ? body : Collections.emptyMap()));
    }

    // ==================== 5. 外键闭包参照完整脱敏子集导出 ====================

    @Operation(summary = "按外键闭包导出确定性 HMAC 一致脱敏测试子集 SQL 包")
    @PostMapping("/subset/export")
    public Result<Map<String, Object>> exportMaskedSubset(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.exportMaskedReferentialSubset(user, body != null ? body : Collections.emptyMap()));
    }

    // ==================== 6A. 多人实时协作排障查询房间 ====================

    @Operation(summary = "查询多人实时协作排障查询房间列表")
    @GetMapping("/collab-rooms")
    public Result<List<Map<String, Object>>> listCollabRooms(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "status", required = false) String status) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.listCollabRooms(user, instanceId, status));
    }

    @Operation(summary = "新建多人实时协作排障查询房间")
    @PostMapping("/collab-rooms")
    public Result<Map<String, Object>> createCollabRoom(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.createCollabRoom(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "获取指定协作房间当前状态")
    @GetMapping("/collab-rooms/{code}")
    public Result<Map<String, Object>> getCollabRoom(@PathVariable("code") String code) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.getCollabRoom(user, code));
    }

    @Operation(summary = "订阅协作排障房间实时事件流")
    @GetMapping(value = "/collab-rooms/{code}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamCollabRoom(@PathVariable("code") String code) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return service.subscribeCollabRoomStream(user, code);
    }

    @Operation(summary = "同步协作房间共享 SQL、成员光标位置与行内批注")
    @PostMapping("/collab-rooms/{code}/sync-state")
    public Result<Map<String, Object>> syncCollabRoomState(
            @PathVariable("code") String code,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.syncCollabRoomState(user, code, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "在协作房间内执行共享只读脱敏 SQL 并向全部协作成员广播结果快照")
    @PostMapping("/collab-rooms/{code}/execute-shared")
    public Result<Map<String, Object>> executeCollabRoomSharedSql(
            @PathVariable("code") String code,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.executeCollabRoomSharedSql(user, code, body != null ? body : Collections.emptyMap()));
    }

    // ==================== 6B. 移动端锁屏离线推送网关 ====================

    @Operation(summary = "注册或更新移动端锁屏离线推送订阅（强制 SSRF 校验与密文凭据落库）")
    @PostMapping("/mobile-push/register")
    public Result<Map<String, Object>> registerMobilePush(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.registerMobilePushSubscription(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "查询当前用户的移动端离线推送订阅列表")
    @GetMapping("/mobile-push/list")
    public Result<List<Map<String, Object>>> listMobilePush(
            @RequestParam(value = "allUsers", required = false) Boolean allUsers) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        boolean queryAll = Boolean.TRUE.equals(allUsers) && privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN");
        return Result.success(service.listMobilePushSubscriptions(user, queryAll));
    }

    @Operation(summary = "向指定移动设备发送离线锁屏唤醒测试推送")
    @PostMapping("/mobile-push/test")
    public Result<Map<String, Object>> testMobilePush(@RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.sendTestMobilePush(user, body != null ? body : Collections.emptyMap()));
    }

    // ==================== 辅助解析 ====================

    private static String extractScopeToken(String apiTokenHeader, String authorizationHeader) {
        if (apiTokenHeader != null && !apiTokenHeader.isBlank()) {
            return apiTokenHeader.trim();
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

    private SysUser tryResolveCurrentUser() {
        try {
            return privilegeGuard.requireAuthenticatedUser();
        } catch (Exception ignored) {
            return null;
        }
    }
}
