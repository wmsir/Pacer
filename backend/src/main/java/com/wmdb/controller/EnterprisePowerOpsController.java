package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.PartitionLifecyclePolicy;
import com.wmdb.model.SensitiveScanFinding;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.EnterprisePowerOpsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 企业级数据库高阶运维与数据安全总控控制器
 * <p>
 * 覆盖时间点闪回、全库敏感字段自动扫描与一键脱敏、跨实例联邦 SQL 查询、分区生命周期自动维护、
 * 数据质量剖析直方图、锁等待阻塞树与死锁解析，以及异构数据库迁移兼容性评估。
 * </p>
 */
@Tag(name = "企业级高阶运维与安全中心", description = "闪回回滚、敏感发现、跨实例联邦查询、分区治理、数据剖析、阻塞树与迁移评估")
@RestController
@RequestMapping("/api/v1/power-ops")
@RequiredArgsConstructor
public class EnterprisePowerOpsController {

    private final EnterprisePowerOpsService powerOpsService;
    private final PrivilegeGuard privilegeGuard;

    // =========================================================================
    // Flagship #1 — 行级时间点闪回与误删改逆向回滚
    // =========================================================================

    @Operation(summary = "解析 Binlog / 审计镜像 / 历史快照，预览逐行 Diff 与逆向补偿 Undo SQL")
    @PostMapping("/flashback/preview")
    public Result<Map<String, Object>> previewFlashback(@RequestBody EnterprisePowerOpsService.FlashbackPreviewRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.previewFlashback(user, request));
    }

    @Operation(summary = "将闪回生成的逆向补偿 SQL 打包创建数据恢复审批工单")
    @PostMapping("/flashback/create-ticket")
    public Result<Map<String, Object>> createFlashbackTicket(@RequestBody EnterprisePowerOpsService.FlashbackTicketRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.createFlashbackTicket(user, request));
    }

    @Operation(summary = "实时直连抽取多方言时间点闪回事件（MySQL Binlog / Oracle&达梦 Versions / TiDB Snapshot / PostgreSQL 逻辑复制槽）并生成 Undo 预览")
    @PostMapping("/flashback/extract-live")
    public Result<Map<String, Object>> extractLiveFlashback(
            @RequestBody EnterprisePowerOpsService.LiveFlashbackExtractRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.extractLiveFlashback(user, request));
    }

    @Operation(summary = "二进制解码 MySQL ROW 格式 Binlog（支持离线 Base64 数据块或直连 COM_BINLOG_DUMP 复制流）并生成 LIFO 逆向补偿 Undo SQL")
    @PostMapping("/flashback/decode-row-binlog")
    public Result<Map<String, Object>> decodeRowBinlog(
            @RequestBody EnterprisePowerOpsService.RowBinlogDecodeRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.decodeRowBinlog(user, request));
    }

    // =========================================================================
    // Flagship #2 — 全库敏感字段自动扫描发现与一键配脱敏
    // =========================================================================

    @Operation(summary = "扫描目标库表敏感字段并持久化分级发现记录")
    @PostMapping("/sensitive-discovery/scan")
    public Result<Map<String, Object>> scanSensitiveColumns(@RequestBody EnterprisePowerOpsService.SensitiveScanRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.scanSensitiveColumns(user, request));
    }

    @Operation(summary = "查询当前租户可见的敏感字段扫描发现列表")
    @GetMapping("/sensitive-discovery/findings")
    public Result<List<SensitiveScanFinding>> listSensitiveFindings(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "dbName", required = false) String dbName,
            @RequestParam(value = "scanBatchId", required = false) String scanBatchId,
            @RequestParam(value = "sensitivityLevel", required = false) String sensitivityLevel,
            @RequestParam(value = "category", required = false) String category,
            @RequestParam(value = "onlyUnapplied", required = false) Boolean onlyUnapplied,
            @RequestParam(value = "limit", defaultValue = "200") int limit) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.listSensitiveFindings(
                user, instanceId, dbName, scanBatchId, sensitivityLevel, category, onlyUnapplied, limit));
    }

    @Operation(summary = "批量一键将扫描发现写入动态脱敏规则库并标记已生效")
    @PostMapping("/sensitive-discovery/apply-rules")
    public Result<Map<String, Object>> applySensitiveMaskingRules(
            @RequestBody EnterprisePowerOpsService.ApplyMaskingRulesRequest request) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        return Result.success(powerOpsService.applyMaskingRulesFromFindings(user, request));
    }

    // =========================================================================
    // Flagship #3 — 跨实例异构联邦 SQL 查询
    // =========================================================================

    @Operation(summary = "跨多个已授权数据库实例执行只读脱敏联邦 SQL 关联与聚合查询")
    @PostMapping("/federated-query/execute")
    public Result<Map<String, Object>> executeFederatedQuery(
            @RequestBody EnterprisePowerOpsService.FederatedQueryRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.executeFederatedQuery(user, request));
    }

    // =========================================================================
    // Flagship #4 — 分区表全生命周期自动预建与清理
    // =========================================================================

    @Operation(summary = "查询当前租户可见的分区生命周期策略列表")
    @GetMapping("/partition-policies")
    public Result<List<PartitionLifecyclePolicy>> listPartitionPolicies(
            @RequestParam(value = "instanceId", required = false) Long instanceId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.listPartitionPolicies(user, instanceId));
    }

    @Operation(summary = "新建或更新分区表自动预建与清理策略")
    @PostMapping("/partition-policies")
    public Result<PartitionLifecyclePolicy> savePartitionPolicy(
            @RequestBody EnterprisePowerOpsService.PartitionPolicySaveRequest request) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        return Result.success(powerOpsService.savePartitionPolicy(user, request));
    }

    @Operation(summary = "删除分区生命周期策略")
    @DeleteMapping("/partition-policies/{id:\\d+}")
    public Result<Void> deletePartitionPolicy(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        powerOpsService.deletePartitionPolicy(user, id);
        return Result.success(null);
    }

    @Operation(summary = "执行或预演指定分区策略（预建未来分区及可选卸载过期分区）")
    @PostMapping("/partition-policies/{id:\\d+}/run")
    public Result<Map<String, Object>> runPartitionPolicy(
            @PathVariable("id") Long id,
            @RequestParam(value = "dryRun", required = false) Boolean dryRunParam,
            @RequestBody(required = false) Map<String, Object> body) {
        boolean dryRun = false;
        if (dryRunParam != null) {
            dryRun = dryRunParam;
        } else if (body != null && body.get("dryRun") != null) {
            dryRun = Boolean.parseBoolean(String.valueOf(body.get("dryRun")));
        }
        SysUser user = dryRun ? privilegeGuard.requireAuthenticatedUser() : privilegeGuard.requireAdminOrDba();
        return Result.success(powerOpsService.runPartitionPolicy(user, id, dryRun));
    }

    // =========================================================================
    // Flagship #5 — 数据质量剖析直方图
    // =========================================================================

    @Operation(summary = "对目标表或单条只读查询执行采样数据质量剖析与 Top-10 直方图统计")
    @PostMapping("/data-profile")
    public Result<Map<String, Object>> profileData(@RequestBody EnterprisePowerOpsService.DataProfileRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.profileData(user, request));
    }

    // =========================================================================
    // Flagship #6 — 锁等待阻塞树与死锁环路解析
    // =========================================================================

    @Operation(summary = "实时分析目标实例锁等待阻塞树与最近死锁事务环路")
    @GetMapping("/blocking-tree")
    public Result<Map<String, Object>> getBlockingTree(
            @RequestParam("instanceId") Long instanceId,
            @RequestParam(value = "includeDeadlock", defaultValue = "true") boolean includeDeadlock) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.analyzeBlockingTree(user, instanceId, includeDeadlock));
    }

    // =========================================================================
    // Flagship #7 — 异构数据库迁移兼容性评估与改写
    // =========================================================================

    @Operation(summary = "评估源方言向目标方言迁移的语法兼容性并输出自动改写 SQL")
    @PostMapping("/migration-assess")
    public Result<Map<String, Object>> assessMigration(
            @RequestBody EnterprisePowerOpsService.MigrationAssessRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.assessMigration(user, request));
    }

    // =========================================================================
    // Flagship #8 — 存储空间树图、碎片膨胀与零命中/冗余索引治理顾问
    // =========================================================================

    @Operation(summary = "采集目标实例库表空间 Treemap、膨胀碎片率、90 天容量预测与零命中/冗余索引清单")
    @GetMapping("/storage-bloat/{instanceId:\\d+}")
    public Result<Map<String, Object>> analyzeStorageBloat(
            @PathVariable("instanceId") Long instanceId,
            @RequestParam(value = "dbName", required = false) String dbName) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.analyzeStorageBloat(user, instanceId, dbName));
    }

    @Operation(summary = "将冗余/零命中索引清理或表空间收缩建议一键生成标准审批工单")
    @PostMapping("/storage-bloat/create-slim-ticket")
    public Result<Map<String, Object>> createStorageSlimTicket(
            @RequestBody EnterprisePowerOpsService.StorageSlimTicketRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.createStorageSlimTicket(user, request));
    }

    @Operation(summary = "查询当前后端副本的高可用集群协调与分布式锁状态")
    @GetMapping("/ha-cluster/status")
    public Result<Map<String, Object>> getHaClusterStatus() {
        privilegeGuard.requireAuthenticatedUser();
        return Result.success(powerOpsService.getHaClusterStatus());
    }
}
