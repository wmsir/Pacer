package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DataExportTaskMapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.DataExportTask;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SysUser;
import com.wmdb.security.BlindWatermarkCodec;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.PrivilegeGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * 受控异步数据导出服务（F6）
 * <p>
 * 1. 支持超过 1000 行的受控大数据导出工单申请（上限默认 100,000 行），强制通过只读 SQL AST 校验与审批；
 * 2. 审批通过后异步流式拉取目标库数据，复用 {@link SqlMaskingResolver} + {@link MaskingEngine} 强制动态脱敏；
 * 3. 输出带 UTF-8 BOM、防 Excel 公式注入转义及导出人/实例/时间防泄密水印头的 CSV 文件，24 小时后自动清理过期文件。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DataExportService {

    private static final int HARD_MAX_EXPORT_ROWS = 200_000;

    private final DataExportTaskMapper exportTaskMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final DbInstanceService dbInstanceService;
    private final SqlQueryService sqlQueryService;
    private final DataMaskingRuleService maskingRuleService;
    private final MaskingEngine maskingEngine;
    private final TargetDataSourceManager targetDataSourceManager;
    private final PrivilegeGuard privilegeGuard;

    @Lazy
    @Autowired(required = false)
    private DataExportService selfProxy;

    @Autowired(required = false)
    private ExportArchiveCryptoService exportArchiveCryptoService;

    @Autowired(required = false)
    private SysUserMapper sysUserMapper;

    @Value("${wmdb.data-dir:./data}")
    private String dataDir = "./data";

    @Value("${wmdb.query.block-masking-side-channel:true}")
    private boolean blockMaskingSideChannel = true;

    public DataExportTask submitExportRequest(SysUser applicant, Long instanceId, String dbName,
                                              String sqlText, Integer maxRows, String reason) {
        if (applicant == null) throw new BusinessException("A0220", "未登录");
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, applicant);
        if (instance.getSupportedOps() != null && !instance.getSupportedOps().isBlank()
                && !instance.getSupportedOps().contains("支持数据导出")) {
            throw new BusinessException("A0403", "目标实例【" + instance.getName() + "】未开放【支持数据导出】权限");
        }
        if (dbName == null || dbName.isBlank()) {
            throw new BusinessException("A0400", "请选择目标数据库");
        }
        if (sqlText == null || sqlText.isBlank()) {
            throw new BusinessException("A0400", "请输入导出用的只读 SELECT SQL 语句");
        }
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String trimmedExportSql = SqlQueryService.stripLeadingComments(sqlText.trim());
        sqlQueryService.validateReadOnlySql(trimmedExportSql, false, dbType);
        if (blockMaskingSideChannel) {
            List<DataMaskingRule> rules = maskingRuleService.listActiveRulesForInstance(instance.getId());
            List<SqlMaskingResolver.SideChannelViolation> violations =
                    SqlMaskingResolver.detectSensitiveSideChannelViolations(trimmedExportSql, dbType, dbName, rules);
            if (!violations.isEmpty()) {
                SqlMaskingResolver.SideChannelViolation first = violations.get(0);
                throw new BusinessException("A0403",
                        "导出申请被拦截：检测到针对脱敏敏感列 [" + first.column() + "] 的侧信道猜解风险（"
                                + first.clause() + " - " + first.reason() + "）");
            }
        }

        int limit = (maxRows == null || maxRows <= 0) ? 50_000 : Math.min(maxRows, HARD_MAX_EXPORT_ROWS);
        String applicantName = (applicant.getRealName() != null && !applicant.getRealName().isBlank())
                ? applicant.getRealName().trim() : applicant.getUsername();

        DataExportTask task = DataExportTask.builder()
                .tenantId(resolveTenant())
                .applicantUsername(applicant.getUsername())
                .applicantName(applicantName)
                .instanceId(instance.getId())
                .instanceName(instance.getName())
                .dbName(dbName.trim())
                .sqlText(sqlText.trim())
                .reason(reason != null && !reason.isBlank() ? reason.trim() : "业务数据离线分析导出")
                .maxRows(limit)
                .format("CSV")
                .status("PENDING")
                .exportedRows(0L)
                .createdAt(new Date())
                .updatedAt(new Date())
                .build();
        exportTaskMapper.insert(task);
        return task;
    }

    public DataExportTask approveAndStartExport(Long taskId, SysUser approver, String comment) {
        if (!privilegeGuard.hasAnyRole(approver, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD")) {
            throw new BusinessException("A0403", "仅管理员、DBA 或开发组长可审批数据导出工单");
        }
        DataExportTask task = exportTaskMapper.selectById(taskId);
        if (task == null) throw new BusinessException("A0404", "导出工单不存在");
        if (!"PENDING".equalsIgnoreCase(task.getStatus())) {
            throw new BusinessException("A0400", "当前导出工单状态为【" + task.getStatus() + "】，仅待审批工单可批准导出");
        }
        dbInstanceService.requireInstanceAccess(task.getInstanceId(), approver);

        Date now = new Date();
        task.setStatus("APPROVED");
        task.setApproverUsername(approver.getUsername());
        task.setApproverName(approver.getRealName() != null ? approver.getRealName() : approver.getUsername());
        task.setApproveComment(comment != null && !comment.isBlank() ? comment.trim() : "同意受控脱敏导出");
        task.setUpdatedAt(now);
        exportTaskMapper.updateById(task);

        String tenantId = resolveTenant();
        if (selfProxy != null) {
            selfProxy.runExportAsync(taskId, tenantId);
        } else {
            runExportAsync(taskId, tenantId);
        }
        return task;
    }

    public DataExportTask rejectExport(Long taskId, SysUser approver, String comment) {
        if (!privilegeGuard.hasAnyRole(approver, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD")) {
            throw new BusinessException("A0403", "无权驳回导出工单");
        }
        DataExportTask task = exportTaskMapper.selectById(taskId);
        if (task == null) throw new BusinessException("A0404", "导出工单不存在");
        if (!"PENDING".equalsIgnoreCase(task.getStatus())) {
            throw new BusinessException("A0400", "仅待审批导出工单可驳回");
        }
        dbInstanceService.requireInstanceAccess(task.getInstanceId(), approver);
        task.setStatus("REJECTED");
        task.setApproverUsername(approver.getUsername());
        task.setApproverName(approver.getRealName() != null ? approver.getRealName() : approver.getUsername());
        task.setApproveComment(comment != null && !comment.isBlank() ? comment.trim() : "不符合数据外发合规要求");
        task.setUpdatedAt(new Date());
        exportTaskMapper.updateById(task);
        return task;
    }

    public List<DataExportTask> listTasks(SysUser user, String status, boolean onlyMine) {
        boolean canReview = privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD");
        QueryWrapper<DataExportTask> qw = new QueryWrapper<DataExportTask>().orderByDesc("id");
        if (onlyMine || !canReview) {
            qw.eq("applicant_username", user.getUsername());
        }
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        qw.last("LIMIT 200");
        List<DataExportTask> list = exportTaskMapper.selectList(qw);
        return list != null ? list : Collections.emptyList();
    }

    public Path resolveDownloadFile(Long taskId, SysUser user) {
        DataExportTask task = exportTaskMapper.selectById(taskId);
        if (task == null) throw new BusinessException("A0404", "导出工单不存在");
        boolean isOwner = user.getUsername() != null && user.getUsername().equalsIgnoreCase(task.getApplicantUsername());
        boolean isPriv = privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR");
        if (!isOwner && !isPriv) {
            throw new BusinessException("A0403", "您无权下载他人的数据导出文件");
        }
        if (!"COMPLETED".equalsIgnoreCase(task.getStatus()) || task.getFilePath() == null) {
            throw new BusinessException("A0400", "导出文件尚未生成或已失效");
        }
        if (task.getExpiresAt() != null && task.getExpiresAt().before(new Date())) {
            task.setStatus("EXPIRED");
            exportTaskMapper.updateById(task);
            throw new BusinessException("A0400", "导出文件已超过 24 小时下载有效期并被自动销毁，请重新申请");
        }
        Path p = Paths.get(task.getFilePath()).normalize();
        if (!Files.isRegularFile(p)) {
            throw new BusinessException("A0404", "导出文件已不存在或已被清理");
        }
        return p;
    }

    @Async("ticketExecutionExecutor")
    public void runExportAsync(Long taskId, String tenantId) {
        String prev = TenantContextHolder.peekTenantId();
        TenantContextHolder.setTenantId(tenantId != null && !tenantId.isBlank() ? tenantId : "1");
        try {
            int claimed = exportTaskMapper.update(null, new UpdateWrapper<DataExportTask>()
                    .eq("id", taskId).eq("status", "APPROVED").set("status", "EXPORTING").set("updated_at", new Date()));
            if (claimed != 1) return;

            DataExportTask task = exportTaskMapper.selectById(taskId);
            if (task == null) return;
            DbInstance instance = dbInstanceMapper.selectById(task.getInstanceId());
            if (instance == null) {
                markFailed(task, "目标数据库实例不存在");
                return;
            }
            String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
            String trimmedSql = SqlQueryService.stripLeadingComments(task.getSqlText().trim());
            sqlQueryService.validateReadOnlySql(trimmedSql, false, dbType);

            String rawUrl = (instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().isBlank())
                    ? instance.getReadOnlyJdbcUrl().trim() : instance.getJdbcUrl();
            String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, rawUrl, JdbcUrlSecurityValidator.validateDbName(task.getDbName()));
            String password = dbInstanceService.resolvePassword(instance);
            List<DataMaskingRule> rules = maskingRuleService.listActiveRulesForInstance(instance.getId());
            if (blockMaskingSideChannel && !rules.isEmpty()) {
                List<SqlMaskingResolver.SideChannelViolation> violations =
                        SqlMaskingResolver.detectSensitiveSideChannelViolations(trimmedSql, dbType, task.getDbName(), rules);
                if (!violations.isEmpty()) {
                    SqlMaskingResolver.SideChannelViolation first = violations.get(0);
                    markFailed(task, "安全拦截：导出 SQL 触发敏感列 [" + first.column() + "] 侧信道保护（" + first.clause() + " - " + first.reason() + "）");
                    return;
                }
            }

            Path exportDir = Paths.get(dataDir, "exports");
            Files.createDirectories(exportDir);
            String filename = "pacer_export_" + taskId + "_" + System.currentTimeMillis() + ".csv";
            Path outFile = exportDir.resolve(filename);

            long rowCount = 0L;
            int maxRows = task.getMaxRows() != null && task.getMaxRows() > 0 ? Math.min(task.getMaxRows(), HARD_MAX_EXPORT_ROWS) : 50_000;
            long wmEpoch = java.time.Instant.now().getEpochSecond();
            String wmTag = "export_" + taskId;
            String wmFingerprint = BlindWatermarkCodec.fingerprint(
                    task.getApplicantUsername(), task.getTenantId(), wmEpoch, wmTag);

            try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, 120);
                 Statement stmt = conn.createStatement();
                 BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(Files.newOutputStream(outFile), StandardCharsets.UTF_8))) {
                try { conn.setReadOnly(true); } catch (Exception ignored) {}
                if (task.getDbName() != null && !task.getDbName().isBlank()) {
                    try { conn.setCatalog(task.getDbName().trim()); } catch (Exception ignored) {}
                }
                stmt.setMaxRows(maxRows);
                stmt.setQueryTimeout(120);

                // UTF-8 BOM + 不可抵赖数据防泄密明/盲双水印注释头
                writer.write('\uFEFF');
                writer.write(BlindWatermarkCodec.embedInText(
                        buildWatermarkHeader(task), task.getApplicantUsername(), task.getTenantId(), wmEpoch, wmTag));

                try (ResultSet rs = stmt.executeQuery(trimmedSql)) {
                    ResultSetMetaData md = rs.getMetaData();
                    int colCount = md.getColumnCount();
                    List<String> colNames = new ArrayList<>(colCount);
                    List<SqlMaskingResolver.ResultColumnMeta> metas = new ArrayList<>(colCount);
                    for (int i = 1; i <= colCount; i++) {
                        String label = md.getColumnLabel(i);
                        String origCol = md.getColumnName(i);
                        String origTbl = md.getTableName(i);
                        String origSchema = md.getSchemaName(i);
                        String display = (label != null && !label.isBlank()) ? label : origCol;
                        colNames.add(display);
                        metas.add(new SqlMaskingResolver.ResultColumnMeta(display, origCol, origTbl, origSchema));
                    }
                    Map<Integer, SqlMaskingResolver.ResolvedMask> resolvedMasks =
                            SqlMaskingResolver.resolveColumnMasks(trimmedSql, dbType, task.getDbName(), rules, metas);

                    // 表头行
                    for (int i = 0; i < colNames.size(); i++) {
                        if (i > 0) writer.write(',');
                        writer.write(escapeCsvCell(colNames.get(i)));
                    }
                    writer.write("\r\n");

                    while (rs.next() && rowCount < maxRows) {
                        for (int i = 1; i <= colCount; i++) {
                            if (i > 1) writer.write(',');
                            Object raw = rs.getObject(i);
                            String val = raw == null ? "" : SqlQueryService.formatCellValue(raw, 8192).text();
                            SqlMaskingResolver.ResolvedMask m = resolvedMasks.get(i - 1);
                            if (m != null && !val.isEmpty()) {
                                if (m.forceFullMask()) {
                                    val = maskingEngine.mask(val, "FULL", null, null);
                                } else if (m.rule() != null) {
                                    DataMaskingRule rule = m.rule();
                                    val = maskingEngine.mask(val, rule.getRuleType(), rule.getCustomRegex(), rule.getCustomReplacement());
                                }
                            }
                            writer.write(escapeCsvCell(val));
                        }
                        writer.write("\r\n");
                        rowCount++;
                    }
                }
            }

            if (exportArchiveCryptoService != null && exportArchiveCryptoService.isEncryptArchiveEnabled()) {
                SysUser applicant = sysUserMapper != null
                        ? sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("username", task.getApplicantUsername()).last("LIMIT 1"))
                        : null;
                ExportArchiveCryptoService.ArchiveResult archiveRes =
                        exportArchiveCryptoService.packageAndDeliverPassword(task, outFile, applicant, wmFingerprint);
                outFile = archiveRes.getZipPath();
                task.setFormat(archiveRes.getArchiveFormat());
            }

            long sizeBytes = Files.size(outFile);
            Date now = new Date();
            task.setStatus("COMPLETED");
            task.setExportedRows(rowCount);
            task.setFilePath(outFile.toAbsolutePath().toString());
            task.setFileSizeBytes(sizeBytes);
            task.setExpiresAt(new Date(now.getTime() + 24L * 3600L * 1000L));
            task.setUpdatedAt(now);
            exportTaskMapper.updateById(task);
            log.info("Async data export #{} completed: {} rows, {} bytes", taskId, rowCount, sizeBytes);
        } catch (Exception e) {
            log.error("Async data export #{} failed: {}", taskId, e.getMessage());
            DataExportTask t = exportTaskMapper.selectById(taskId);
            if (t != null) markFailed(t, e.getMessage());
        } finally {
            if (prev != null && !prev.isBlank()) TenantContextHolder.setTenantId(prev);
            else TenantContextHolder.clear();
        }
    }

    public static String buildWatermarkHeader(DataExportTask task) {
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
        return "# WATERMARK | Pacer 受控脱敏导出 | 工单号: #" + task.getId()
                + " | 申请人: " + (task.getApplicantName() != null ? task.getApplicantName() : task.getApplicantUsername())
                + " (" + task.getApplicantUsername() + ")"
                + " | 审批人: " + (task.getApproverName() != null ? task.getApproverName() : "-")
                + " | 目标: " + task.getInstanceName() + "/" + task.getDbName()
                + " | 导出时间: " + ts + "\r\n";
    }

    public static String escapeCsvCell(String s) {
        if (s == null) return "";
        String val = s;
        if (!val.isEmpty() && ("=+-@".indexOf(val.charAt(0)) >= 0) && !val.matches("^[+-]?\\d+(?:\\.\\d+)?$")) {
            val = "'" + val;
        }
        if (val.contains(",") || val.contains("\"") || val.contains("\n") || val.contains("\r")) {
            return "\"" + val.replace("\"", "\"\"") + "\"";
        }
        return val;
    }

    @Scheduled(fixedDelay = 300_000L)
    public void cleanupExpiredExports() {
        try {
            List<DataExportTask> expired = exportTaskMapper.selectList(
                    new QueryWrapper<DataExportTask>()
                            .eq("status", "COMPLETED")
                            .lt("expires_at", new Date())
                            .last("LIMIT 50"));
            if (expired == null) return;
            for (DataExportTask t : expired) {
                if (t.getFilePath() != null) {
                    try { Files.deleteIfExists(Paths.get(t.getFilePath())); } catch (Exception ignored) {}
                }
                t.setStatus("EXPIRED");
                t.setFilePath(null);
                t.setUpdatedAt(new Date());
                exportTaskMapper.updateById(t);
            }
        } catch (Exception e) {
            log.debug("Cleanup expired exports skipped: {}", e.getMessage());
        }
    }

    private void markFailed(DataExportTask task, String err) {
        task.setStatus("FAILED");
        task.setErrorMessage(err != null && err.length() > 1000 ? err.substring(0, 997) + "..." : err);
        task.setUpdatedAt(new Date());
        exportTaskMapper.updateById(task);
    }

    private String resolveTenant() {
        String t = TenantContextHolder.getTenantId();
        return (t == null || t.isBlank() || "public".equalsIgnoreCase(t)) ? "1" : t.trim();
    }
}
