package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.UltimatePlatformService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * V15 企业级平台核心能力控制器
 * <p>
 * 涵盖 CDC 流式复制管道、版本化 Schema 迁移台账、生产 SQL 流量影子回放、数据库开发分支沙箱、
 * 零 SQL 参数化运营操作卡片、定时脱敏报表订阅、协作式交互 SQL 笔记本及外键关联行钻取。
 * </p>
 */
@Tag(name = "企业级平台核心能力中心", description = "CDC 流式复制、Schema 迁移台账、影子流量回放、数据库分支、零 SQL 卡片、定时报表、SQL 笔记本与外键钻取")
@RestController
@RequestMapping("/api/v1/platform-parity")
@RequiredArgsConstructor
public class UltimatePlatformController {

    private final UltimatePlatformService service;
    private final PrivilegeGuard privilegeGuard;

    // ==================== 1. CDC 流式复制管道 ====================

    @Operation(summary = "查询当前租户的 CDC 流式复制管道列表")
    @GetMapping("/cdc/pipelines")
    public Result<List<Map<String, Object>>> listCdcPipelines(
            @RequestParam(value = "sourceInstanceId", required = false) Long sourceInstanceId,
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "status", required = false) String status) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Long resolvedInst = sourceInstanceId != null ? sourceInstanceId : instanceId;
        return Result.success(service.listCdcPipelines(user, resolvedInst, status));
    }

    @Operation(summary = "新建或更新 CDC 流式复制管道")
    @PostMapping("/cdc/pipelines")
    public Result<Map<String, Object>> saveCdcPipeline(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        return Result.success(service.saveCdcPipeline(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "触发 CDC 管道全量快照与增量位点同步")
    @PostMapping("/cdc/pipelines/{id:\\d+}/run-sync")
    public Result<Map<String, Object>> runCdcSync(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        return Result.success(service.runCdcSync(user, id, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "暂停 CDC 复制管道")
    @PostMapping("/cdc/pipelines/{id:\\d+}/pause")
    public Result<Map<String, Object>> pauseCdcPipeline(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        return Result.success(service.pauseCdcPipeline(user, id));
    }

    @Operation(summary = "执行 CDC 源目标表行数与确定性 CRC/SHA-256 校验对账")
    @PostMapping("/cdc/pipelines/{id:\\d+}/verify-checksum")
    public Result<Map<String, Object>> verifyCdcChecksum(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.verifyCdcChecksum(user, id, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "触发 CDC 物理 DELETE 差集对账与同步清理")
    @PostMapping("/cdc/pipelines/{id:\\d+}/reconcile-deletes")
    public Result<Map<String, Object>> reconcileCdcDeletes(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        return Result.success(service.reconcileCdcDeletes(user, id, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "查询后台持续 CDC 守护调度器运行状态")
    @GetMapping("/cdc/worker-status")
    public Result<Map<String, Object>> getCdcWorkerStatus() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.getCdcWorkerStatus(user));
    }

    // ==================== 2. 版本化 Schema 迁移台账 ====================

    @Operation(summary = "查询版本化 Schema 迁移台账列表")
    @GetMapping("/migrations/list")
    public Result<List<Map<String, Object>>> listMigrations(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "dbName", required = false) String dbName,
            @RequestParam(value = "state", required = false) String state) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.listMigrations(user, instanceId, dbName, state));
    }

    @Operation(summary = "批量导入版本化迁移脚本并计算 CRC32 与乱序校验")
    @PostMapping("/migrations/import")
    public Result<Map<String, Object>> importMigrations(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.importMigrations(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "为目标库打基线版本标记")
    @PostMapping("/migrations/baseline")
    public Result<Map<String, Object>> baselineMigrations(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        return Result.success(service.baselineMigrations(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "校验迁移台账 CRC32 漂移与版本乱序完整性")
    @PostMapping("/migrations/verify")
    public Result<Map<String, Object>> verifyMigrations(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.verifyMigrations(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "为待应用迁移版本一键生成受控审批工单")
    @PostMapping("/migrations/{id:\\d+}/apply-ticket")
    public Result<Map<String, Object>> applyMigrationTicket(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.applyMigrationTicket(user, id, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "为指定版本生成成对 U__ 降级回滚受控审批工单")
    @PostMapping("/migrations/{id:\\d+}/undo-ticket")
    public Result<Map<String, Object>> createUndoMigrationTicket(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.createUndoMigrationTicket(user, id, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "接收 Git Push Webhook 自动同步 migrations/*.sql 迁移脚本（支持 V__/R__/U__）")
    @PostMapping("/migrations/git-webhook")
    public Result<Map<String, Object>> ingestGitMigrationWebhook(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.ingestGitPushMigrationsWebhook(user, body != null ? body : Collections.emptyMap()));
    }

    // ==================== 3. 生产 SQL 流量回放与影子压测 ====================

    @Operation(summary = "查询 SQL 流量影子回放任务列表")
    @GetMapping("/replay/jobs")
    public Result<List<Map<String, Object>>> listReplayJobs(
            @RequestParam(value = "sourceInstanceId", required = false) Long sourceInstanceId,
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "status", required = false) String status) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Long resolvedInst = sourceInstanceId != null ? sourceInstanceId : instanceId;
        return Result.success(service.listReplayJobs(user, resolvedInst, status));
    }

    @Operation(summary = "从查询审计日志或手工列表采集只读 SQL 流量")
    @PostMapping("/replay/capture")
    public Result<Map<String, Object>> captureWorkload(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.captureWorkload(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "执行影子实例并发流量回放并生成 P50/P95/P99 退化矩阵与 EXPLAIN 全表扫描退化报告")
    @PostMapping("/replay/jobs/{id:\\d+}/execute")
    public Result<Map<String, Object>> executeReplayJob(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.executeReplayJob(user, id, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "查询异步影子流量回放任务实时进度与报告")
    @GetMapping("/replay/jobs/{id:\\d+}/status")
    public Result<Map<String, Object>> getReplayJobStatus(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.getReplayJobStatus(user, id));
    }

    // ==================== 4. 数据库分支沙箱 ====================

    @Operation(summary = "查询开发特性数据库分支沙箱列表")
    @GetMapping("/branches")
    public Result<List<Map<String, Object>>> listBranches(
            @RequestParam(value = "parentInstanceId", required = false) Long parentInstanceId,
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "status", required = false) String status) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Long resolvedInst = parentInstanceId != null ? parentInstanceId : instanceId;
        return Result.success(service.listSandboxBranches(user, resolvedInst, status));
    }

    @Operation(summary = "从主干库克隆隔离开发分支沙箱（支持纯结构或脱敏采样种子）")
    @PostMapping("/branches/create")
    public Result<Map<String, Object>> createBranch(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.createSandboxBranch(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "计算分支与主干结构差异并一键创建合并审批工单")
    @PostMapping("/branches/{id:\\d+}/diff-merge-ticket")
    public Result<Map<String, Object>> diffAndMergeBranch(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.diffAndCreateMergeTicket(user, id, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "销毁隔离开发分支沙箱")
    @PostMapping("/branches/{id:\\d+}/drop")
    public Result<Map<String, Object>> dropBranch(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.dropSandboxBranch(user, id));
    }

    // ==================== 5. 零 SQL 参数化运营操作卡片 ====================

    @Operation(summary = "查询当前用户可见的零 SQL 运营操作卡片")
    @GetMapping("/action-cards")
    public Result<List<Map<String, Object>>> listActionCards(
            @RequestParam(value = "category", required = false) String category,
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "includeDisabled", required = false) Boolean includeDisabled) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.listActionCards(user, category, instanceId, includeDisabled));
    }

    @Operation(summary = "DBA 新建或编辑零 SQL 参数化运营操作卡片")
    @PostMapping("/action-cards")
    public Result<Map<String, Object>> saveActionCard(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        return Result.success(service.saveActionCard(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "按表单参数安全执行运营操作卡片（只读脱敏查询或受控单行订正提单）")
    @PostMapping("/action-cards/{id:\\d+}/execute")
    public Result<Map<String, Object>> executeActionCard(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.executeActionCard(user, id, body != null ? body : Collections.emptyMap()));
    }

    // ==================== 6. 企业级定时脱敏报表订阅 ====================

    @Operation(summary = "查询定时脱敏报表订阅列表")
    @GetMapping("/report-subscriptions")
    public Result<List<Map<String, Object>>> listReportSubscriptions(
            @RequestParam(value = "instanceId", required = false) Long instanceId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.listReportSubscriptions(user, instanceId));
    }

    @Operation(summary = "新建或更新定时脱敏报表订阅")
    @PostMapping("/report-subscriptions")
    public Result<Map<String, Object>> saveReportSubscription(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.saveReportSubscription(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "立即手工试跑定时脱敏报表并推送")
    @PostMapping("/report-subscriptions/{id:\\d+}/run-now")
    public Result<Map<String, Object>> runReportSubscriptionNow(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.runReportSubscriptionNow(user, id));
    }

    // ==================== 7. 协作式交互 SQL 笔记本 ====================

    @Operation(summary = "查询当前用户可见的交互式 SQL 笔记本列表")
    @GetMapping("/notebooks")
    public Result<List<Map<String, Object>>> listNotebooks(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "tag", required = false) String tag,
            @RequestParam(value = "sharedOnly", required = false) Boolean sharedOnly) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.listNotebooks(user, keyword, tag, sharedOnly));
    }

    @Operation(summary = "新建或保存交互式 SQL 笔记本")
    @PostMapping("/notebooks")
    public Result<Map<String, Object>> saveNotebook(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.saveNotebook(user, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "执行 SQL 笔记本单个代码块（支持 $cell_N 上游结果 CTE 联动与脱敏）")
    @PostMapping("/notebooks/{id:\\d+}/execute-cell")
    public Result<Map<String, Object>> executeNotebookCell(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.executeNotebookCell(user, id, body != null ? body : Collections.emptyMap()));
    }

    @Operation(summary = "导出独立离线转义 HTML 笔记本分析报告")
    @GetMapping("/notebooks/{id:\\d+}/export-html")
    public ResponseEntity<String> exportNotebookHtml(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String html = service.exportNotebookHtml(user, id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"sql-notebook-" + id + ".html\"")
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .body(html);
    }

    // ==================== 8. 外键关联行钻取 ====================

    @Operation(summary = "发现物理与虚拟外键并钻取脱敏父子表关联记录")
    @PostMapping("/related-rows")
    public Result<Map<String, Object>> drillDownRelatedRows(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.drillDownRelatedRows(user, body != null ? body : Collections.emptyMap()));
    }
}
