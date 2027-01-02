package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.CustomPolicyDslAndBackupService;
import com.wmdb.service.JitAccessAndCalendarService;
import com.wmdb.service.PlanRegressionAndTopologyService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * V18 巅峰企业级数据库治理控制中心控制器
 * <p>
 * 统一挂载 {@code /api/v1/zenith-gov}，全接口强制登录鉴权（未认证统一返回 HTTP 401 code=A0220），提供：
 * 1. 执行计划退化基线管理与优化器 Hint 固钉；
 * 2. 主从复制拓扑图谱、延迟监测与切换就绪度体检；
 * 3. PostgreSQL 行级安全（RLS）可视化策略设计与多租户沙盒隔离预演；
 * 4. JIT 零常设特权临时访问授权、一次性令牌签发、秒级熔断吊销与会话回放审计；
 * 5. 企业全局变更日历、同表碰撞与封网冲突热力图及错峰黄金窗口推荐；
 * 6. Policy-as-Code 自定义 SQL 审核规则 DSL 引擎与正反例沙盒测试矩阵；
 * 7. Fail-Closed 变更前镜像回滚快照与一键生成逆向恢复工单。
 * </p>
 */
@Tag(name = "巅峰企业级治理与零信任变更中心", description = "执行计划退化、主从拓扑、PG RLS、JIT 临时授权、变更日历热力图、自定义规则 DSL 与 Fail-Closed 回滚快照")
@RestController
@RequestMapping("/api/v1/zenith-gov")
@RequiredArgsConstructor
public class ZenithEnterpriseController {

    private final PlanRegressionAndTopologyService planRegressionAndTopologyService;
    private final JitAccessAndCalendarService jitAccessAndCalendarService;
    private final CustomPolicyDslAndBackupService customPolicyDslAndBackupService;
    private final PrivilegeGuard privilegeGuard;

    // ==================== 1. 执行计划退化检测与 Hint 基线固钉 ====================

    @Operation(summary = "查询执行计划基线与退化监控列表")
    @GetMapping("/plan-baselines")
    public Result<List<Map<String, Object>>> listPlanBaselines(
            @RequestParam(value = "instanceId", required = false) Long instanceId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(planRegressionAndTopologyService.listPlanBaselines(user, instanceId));
    }

    @Operation(summary = "采集或登记 SQL 执行计划基线")
    @PostMapping("/plan-baselines")
    public Result<Map<String, Object>> createPlanBaseline(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(planRegressionAndTopologyService.captureOrCheckPlanBaseline(user, safeMap(body)));
    }

    @Operation(summary = "对比检测指定 SQL 是否发生执行计划退化")
    @PostMapping("/plan-baselines/check")
    public Result<Map<String, Object>> checkPlanBaseline(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(planRegressionAndTopologyService.captureOrCheckPlanBaseline(user, safeMap(body)));
    }

    @Operation(summary = "为指定基线生成并校验方言原生优化器 Hint 固钉语句")
    @PostMapping("/plan-baselines/{id:\\d+}/pin-hint")
    public Result<Map<String, Object>> pinPlanBaselineHint(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(planRegressionAndTopologyService.generateAndVerifyPinnedHintSql(user, id, safeMap(body)));
    }

    // ==================== 2. 主从复制拓扑图谱与切换就绪度体检 ====================

    @Operation(summary = "探测主从复制拓扑、GTID/LSN 延迟、只读漂移与切换就绪度评分")
    @PostMapping("/replication/topology")
    public Result<Map<String, Object>> inspectReplicationTopology(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(planRegressionAndTopologyService.inspectReplicationTopology(user, safeMap(body)));
    }

    // ==================== 3. PostgreSQL 行级安全（RLS）策略与多租户模拟 ====================

    @Operation(summary = "查询已保存的 PostgreSQL 行级安全（RLS）策略列表")
    @GetMapping("/rls/policies")
    public Result<List<Map<String, Object>>> listRlsPolicies(
            @RequestParam(value = "instanceId", required = false) Long instanceId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(planRegressionAndTopologyService.listRlsPolicies(user, instanceId));
    }

    @Operation(summary = "可视化构建并持久化 PostgreSQL 行级安全（RLS）策略 DDL")
    @PostMapping("/rls/policies")
    public Result<Map<String, Object>> saveRlsPolicy(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(planRegressionAndTopologyService.buildAndSaveRlsPolicy(user, safeMap(body)));
    }

    @Operation(summary = "在强制回滚事务沙盒中执行多租户角色 RLS 可见性隔离模拟")
    @PostMapping("/rls/simulate")
    public Result<Map<String, Object>> simulateRlsPolicies(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(planRegressionAndTopologyService.simulateRlsMultiTenantVisibility(user, safeMap(body)));
    }

    // ==================== 4. JIT 零常设特权临时访问授权与会话回放 ====================

    @Operation(summary = "查询 JIT 零常设特权临时访问授权列表")
    @GetMapping("/jit/grants")
    public Result<List<Map<String, Object>>> listJitGrants(
            @RequestParam(value = "status", required = false) String status) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(jitAccessAndCalendarService.listJitGrants(user, status));
    }

    @Operation(summary = "提交 JIT 零常设特权临时访问授权申请（15~240 分钟有界时长）")
    @PostMapping("/jit/grants")
    public Result<Map<String, Object>> requestJitGrant(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(jitAccessAndCalendarService.requestJitGrant(user, safeMap(body)));
    }

    @Operation(summary = "批准 JIT 临时访问授权并签发一次性临时令牌")
    @PostMapping("/jit/grants/{id:\\d+}/approve")
    public Result<Map<String, Object>> approveJitGrant(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> m = safeMap(body);
        return Result.success(jitAccessAndCalendarService.approveJitGrant(user, id, strOr(m, "comment", "reason")));
    }

    @Operation(summary = "驳回 JIT 临时访问授权申请")
    @PostMapping("/jit/grants/{id:\\d+}/reject")
    public Result<Map<String, Object>> rejectJitGrant(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> m = safeMap(body);
        return Result.success(jitAccessAndCalendarService.rejectJitGrant(user, id, strOr(m, "comment", "reason")));
    }

    @Operation(summary = "立即熔断吊销活跃或待审批的 JIT 临时访问授权")
    @PostMapping("/jit/grants/{id:\\d+}/revoke")
    public Result<Map<String, Object>> revokeJitGrant(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> m = safeMap(body);
        return Result.success(jitAccessAndCalendarService.revokeJitGrantNow(user, id, strOr(m, "reason", "comment")));
    }

    @Operation(summary = "查询指定 JIT 临时授权会话的 SQL 执行回放审计记录")
    @GetMapping("/jit/grants/{id:\\d+}/transcript")
    public Result<Map<String, Object>> getJitTranscript(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(jitAccessAndCalendarService.getJitPlaybackTranscript(user, id));
    }

    // ==================== 5. 企业全局变更日历与封网冲突热力图 ====================

    @Operation(summary = "查询企业全局变更日历、封网冲突热力图与 Top 3 低风险推荐窗口")
    @GetMapping("/change-calendar")
    public Result<Map<String, Object>> getChangeCalendar(
            @RequestParam(value = "startDate", required = false) String startDate,
            @RequestParam(value = "endDate", required = false) String endDate,
            @RequestParam(value = "instanceId", required = false) Long instanceId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(jitAccessAndCalendarService.getChangeCalendarAndHeatmap(user, startDate, endDate, instanceId));
    }

    // ==================== 6. Policy-as-Code 自定义 SQL 审核规则 DSL ====================

    @Operation(summary = "查询自定义 SQL 审核规则 DSL 列表")
    @GetMapping("/policy-dsl/rules")
    public Result<List<Map<String, Object>>> listPolicyDslRules() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(customPolicyDslAndBackupService.listDslRules(user));
    }

    @Operation(summary = "新建或更新自定义 SQL 审核规则 DSL")
    @PostMapping("/policy-dsl/rules")
    public Result<Map<String, Object>> savePolicyDslRule(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(customPolicyDslAndBackupService.saveDslRule(user, safeMap(body)));
    }

    @Operation(summary = "删除指定自定义 SQL 审核规则 DSL（查询参数或请求体）")
    @DeleteMapping("/policy-dsl/rules")
    public Result<Map<String, Object>> deletePolicyDslRule(
            @RequestParam(value = "id", required = false) Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Long targetId = id != null ? id : parseLong(safeMap(body).get("id"));
        if (targetId == null) {
            throw new BusinessException("A0400", "必须指定待删除的自定义规则 ID");
        }
        return Result.success(customPolicyDslAndBackupService.deleteDslRule(user, targetId));
    }

    @Operation(summary = "删除指定自定义 SQL 审核规则 DSL（路径变量）")
    @DeleteMapping("/policy-dsl/rules/{id:\\d+}")
    public Result<Map<String, Object>> deletePolicyDslRuleByPath(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(customPolicyDslAndBackupService.deleteDslRule(user, id));
    }

    @Operation(summary = "使用已启用的自定义规则 DSL 批量评估目标 SQL")
    @PostMapping("/policy-dsl/evaluate")
    public Result<Map<String, Object>> evaluatePolicyDsl(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> m = safeMap(body);
        return Result.success(customPolicyDslAndBackupService.evaluateSqlAgainstDslRules(
                user,
                str(m.get("sql")),
                str(m.get("env")),
                parseLongList(m.get("ruleIds"))));
    }

    @Operation(summary = "执行自定义规则 DSL 正反例可视化沙盒测试矩阵并落库测试结论")
    @PostMapping("/policy-dsl/sandbox-test")
    public Result<Map<String, Object>> runPolicyDslSandboxTest(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(customPolicyDslAndBackupService.runDslRuleSandboxTest(user, safeMap(body)));
    }

    // ==================== 7. Fail-Closed 变更前镜像回滚快照与逆向恢复工单 ====================

    @Operation(summary = "查询工单变更前镜像回滚快照列表（含实时 SHA-256 完整性核验状态）")
    @GetMapping("/rollback-snapshots")
    public Result<List<Map<String, Object>>> listRollbackSnapshots(
            @RequestParam(value = "ticketId", required = false) Long ticketId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(customPolicyDslAndBackupService.listTicketRollbackSnapshots(user, ticketId));
    }

    @Operation(summary = "采集并持久化 Fail-Closed 变更前镜像回滚快照")
    @PostMapping("/rollback-snapshots")
    public Result<Map<String, Object>> captureRollbackSnapshot(
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(customPolicyDslAndBackupService.captureAndPersistRollbackSnapshot(user, safeMap(body)));
    }

    @Operation(summary = "核验快照 SHA-256 完整性并一键生成预填充逆向回滚工单")
    @PostMapping("/rollback-snapshots/{id:\\d+}/create-restore-ticket")
    public Result<Map<String, Object>> createReverseRestoreTicket(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(customPolicyDslAndBackupService.createReverseRestoreTicket(user, id));
    }

    // ==================== 参数解析辅助 ====================

    private static Map<String, Object> safeMap(Map<String, Object> body) {
        return body != null ? body : Collections.emptyMap();
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static String strOr(Map<String, Object> map, String primaryKey, String fallbackKey) {
        String p = str(map.get(primaryKey));
        return !p.isEmpty() ? p : str(map.get(fallbackKey));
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
