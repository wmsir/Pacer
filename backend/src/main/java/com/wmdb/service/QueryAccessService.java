package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDescribeStatement;
import com.alibaba.druid.sql.ast.statement.SQLExplainStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowStatement;
import com.alibaba.druid.sql.visitor.SchemaStatVisitor;
import com.alibaba.druid.stat.TableStat;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.QueryAccessRequestMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.QueryAccessRequest;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.utils.InstanceExecConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 库表级限时查询权限申请与审批回收服务（F2）
 * <p>
 * 1. 支持按「实例 + 数据库 + 表清单（或整库 *）」申请临时只读查询权限，有效期 1~720 小时；
 * 2. 审批通过后自动计算到期时间 {@code expiresAt}，到期后由定时任务自动置为 {@code EXPIRED} 收回权限；
 * 3. 在实例开启 {@code execParams.requireTableQueryGrant=true} 时，由 {@link SqlQueryService} 通过 Druid AST 逐表强制校验，
 *    未获有效授权或已过期的表直接拦截并提示前往申请。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QueryAccessService {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final QueryAccessRequestMapper requestMapper;
    private final DbInstanceService dbInstanceService;
    private final PrivilegeGuard privilegeGuard;
    private final ObjectMapper objectMapper;

    public QueryAccessRequest submitRequest(SysUser applicant, Long instanceId, String dbName,
                                            List<String> tables, Integer expireHours, String reason) {
        if (applicant == null) throw new BusinessException("A0220", "未登录或用户不存在");
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, applicant);
        if (dbName == null || dbName.trim().isEmpty()) {
            throw new BusinessException("A0400", "请选择需要申请查询权限的目标数据库");
        }
        List<String> cleanTables = normalizeTables(tables);
        if (cleanTables.isEmpty()) {
            throw new BusinessException("A0400", "请至少指定一张目标表（或输入 * 申请整库查询权限）");
        }
        int hours = (expireHours == null || expireHours <= 0) ? 24 : Math.min(expireHours, 720);
        String applicantName = (applicant.getRealName() != null && !applicant.getRealName().isBlank())
                ? applicant.getRealName().trim() : applicant.getUsername();

        QueryAccessRequest req = QueryAccessRequest.builder()
                .tenantId(resolveTenant())
                .applicantUsername(applicant.getUsername())
                .applicantName(applicantName)
                .instanceId(instance.getId())
                .instanceName(instance.getName())
                .dbName(dbName.trim())
                .tableNames(writeJson(cleanTables))
                .reason(reason != null ? reason.trim() : "日常业务数据排查查询")
                .expireHours(hours)
                .status("PENDING")
                .createdAt(new Date())
                .updatedAt(new Date())
                .build();
        requestMapper.insert(req);
        return req;
    }

    public QueryAccessRequest approveRequest(Long id, SysUser approver, String comment) {
        if (!privilegeGuard.hasAnyRole(approver, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD")) {
            throw new BusinessException("A0403", "仅管理员、DBA 或开发组长可审批查询权限申请");
        }
        QueryAccessRequest req = requestMapper.selectById(id);
        if (req == null) throw new BusinessException("A0404", "查询权限申请不存在");
        if (!"PENDING".equalsIgnoreCase(req.getStatus())) {
            throw new BusinessException("A0400", "当前申请状态为【" + req.getStatus() + "】，仅待审批申请可通过");
        }
        // 校验资源组隔离
        dbInstanceService.requireInstanceAccess(req.getInstanceId(), approver);

        Date now = new Date();
        int hours = req.getExpireHours() != null && req.getExpireHours() > 0 ? req.getExpireHours() : 24;
        Date expires = new Date(now.getTime() + hours * 3600L * 1000L);
        String approverName = (approver.getRealName() != null && !approver.getRealName().isBlank())
                ? approver.getRealName().trim() : approver.getUsername();

        req.setStatus("APPROVED");
        req.setApproverUsername(approver.getUsername());
        req.setApproverName(approverName);
        req.setApproveComment(comment != null && !comment.isBlank() ? comment.trim() : "审批通过");
        req.setApprovedAt(now);
        req.setExpiresAt(expires);
        req.setUpdatedAt(now);
        requestMapper.updateById(req);
        return req;
    }

    public QueryAccessRequest rejectRequest(Long id, SysUser approver, String comment) {
        if (!privilegeGuard.hasAnyRole(approver, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD")) {
            throw new BusinessException("A0403", "仅管理员、DBA 或开发组长可驳回查询权限申请");
        }
        QueryAccessRequest req = requestMapper.selectById(id);
        if (req == null) throw new BusinessException("A0404", "查询权限申请不存在");
        if (!"PENDING".equalsIgnoreCase(req.getStatus())) {
            throw new BusinessException("A0400", "仅待审批申请可执行驳回");
        }
        dbInstanceService.requireInstanceAccess(req.getInstanceId(), approver);

        Date now = new Date();
        req.setStatus("REJECTED");
        req.setApproverUsername(approver.getUsername());
        req.setApproverName(approver.getRealName() != null ? approver.getRealName() : approver.getUsername());
        req.setApproveComment(comment != null && !comment.isBlank() ? comment.trim() : "不符合最小权限原则");
        req.setApprovedAt(now);
        req.setUpdatedAt(now);
        requestMapper.updateById(req);
        return req;
    }

    public QueryAccessRequest revokeRequest(Long id, SysUser operator, String comment) {
        QueryAccessRequest req = requestMapper.selectById(id);
        if (req == null) throw new BusinessException("A0404", "查询权限申请不存在");
        boolean isOwner = operator.getUsername() != null && operator.getUsername().equalsIgnoreCase(req.getApplicantUsername());
        boolean isApprover = privilegeGuard.hasAnyRole(operator, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD");
        if (!isOwner && !isApprover) {
            throw new BusinessException("A0403", "无权回收他人的查询权限");
        }
        req.setStatus("REVOKED");
        req.setApproveComment(comment != null && !comment.isBlank() ? comment.trim() : "已主动回收权限");
        req.setUpdatedAt(new Date());
        requestMapper.updateById(req);
        return req;
    }

    public List<QueryAccessRequest> listRequests(SysUser currentUser, String status, boolean onlyMine) {
        sweepExpiredRequests();
        boolean canReview = privilegeGuard.hasAnyRole(currentUser, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD");
        QueryWrapper<QueryAccessRequest> qw = new QueryWrapper<QueryAccessRequest>().orderByDesc("id");
        if (onlyMine || !canReview) {
            qw.eq("applicant_username", currentUser.getUsername());
        }
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        qw.last("LIMIT 200");
        List<QueryAccessRequest> list = requestMapper.selectList(qw);
        return list != null ? list : Collections.emptyList();
    }

    public List<QueryAccessRequest> listActiveGrantsForUser(String username, Long instanceId, String dbName) {
        if (username == null || username.isBlank()) return Collections.emptyList();
        QueryWrapper<QueryAccessRequest> qw = new QueryWrapper<QueryAccessRequest>()
                .eq("applicant_username", username)
                .eq("status", "APPROVED")
                .gt("expires_at", new Date())
                .orderByDesc("expires_at");
        if (instanceId != null) qw.eq("instance_id", instanceId);
        if (dbName != null && !dbName.isBlank()) qw.eq("db_name", dbName.trim());
        List<QueryAccessRequest> list = requestMapper.selectList(qw);
        return list != null ? list : Collections.emptyList();
    }

    /**
     * 当目标实例开启库表级精细查询授权（requireTableQueryGrant=true）时，强制校验用户对 SQL 中涉及的全部表拥有有效未过期的查询授权。
     */
    public void enforceTableQueryAccess(SysUser user, DbInstance instance, String dbName, String sql, String dbType) {
        if (user == null || instance == null) return;
        InstanceExecConfig cfg = InstanceExecConfig.parse(instance);
        if (!Boolean.TRUE.equals(cfg.getRequireTableQueryGrant())) {
            return;
        }
        if (privilegeGuard != null && privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA")) {
            return;
        }

        Set<String> referencedTables = extractReferencedTables(sql, dbType);
        if (referencedTables.isEmpty()) {
            return;
        }

        List<QueryAccessRequest> grants = listActiveGrantsForUser(user.getUsername(), instance.getId(), null);
        // 按目标库维度构建授权表映射，严禁剥离 schema 前缀绕过跨库查询管控
        Map<String, Set<String>> grantedTablesByDb = new HashMap<>();
        Set<String> wildcardDbs = new HashSet<>();
        boolean globalWildcard = false;
        String normDb = dbName != null ? dbName.trim().toLowerCase(Locale.ROOT) : "";

        for (QueryAccessRequest g : grants) {
            String gDb = g.getDbName() != null ? g.getDbName().trim().toLowerCase(Locale.ROOT) : "";
            for (String t : readJson(g.getTableNames())) {
                String lt = t.trim().toLowerCase(Locale.ROOT);
                if (lt.isEmpty()) continue;
                if ("*".equals(gDb) && "*".equals(lt)) {
                    globalWildcard = true;
                } else if ("*".equals(lt)) {
                    wildcardDbs.add(gDb);
                } else {
                    grantedTablesByDb.computeIfAbsent(gDb, k -> new HashSet<>()).add(lt);
                }
            }
        }
        if (globalWildcard) {
            return;
        }

        List<String> unauthorized = new ArrayList<>();
        for (String tbl : referencedTables) {
            String clean = tbl.replace("`", "").replace("\"", "").trim().toLowerCase(Locale.ROOT);
            String targetSchema;
            String bareTable;
            int dot = clean.lastIndexOf('.');
            if (dot > 0) {
                targetSchema = clean.substring(0, dot);
                bareTable = clean.substring(dot + 1);
            } else {
                targetSchema = normDb;
                bareTable = clean;
            }
            boolean allowed = wildcardDbs.contains(targetSchema)
                    || grantedTablesByDb.getOrDefault(targetSchema, Collections.emptySet()).contains(bareTable)
                    || grantedTablesByDb.getOrDefault(targetSchema, Collections.emptySet()).contains(clean)
                    || grantedTablesByDb.getOrDefault("*", Collections.emptySet()).contains(bareTable);
            if (!allowed) {
                unauthorized.add(tbl);
            }
        }
        if (!unauthorized.isEmpty()) {
            throw new BusinessException("A0403",
                    "当前实例已开启精细库表级查询授权管控，您暂无表 [" + String.join(", ", unauthorized)
                            + "] 的有效查询权限（或授权已到期自动收回），请前往【查询权限申请】提交临时库表查询审批。");
        }
    }

    /**
     * 使用 Druid AST 提取只读查询 SQL 中引用的所有业务表名（自动忽略 SHOW / DESCRIBE / EXPLAIN 元数据语句）。
     */
    public static Set<String> extractReferencedTables(String sql, String dbType) {
        if (sql == null || sql.isBlank()) return Collections.emptySet();
        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        try {
            List<SQLStatement> stmts = SQLUtils.parseStatements(sql, druidType);
            if (stmts == null || stmts.isEmpty()) return Collections.emptySet();
            Set<String> tables = new LinkedHashSet<>();
            for (SQLStatement stmt : stmts) {
                if (stmt instanceof SQLShowStatement || stmt instanceof SQLDescribeStatement || stmt instanceof SQLExplainStatement) {
                    continue;
                }
                SchemaStatVisitor visitor = SQLUtils.createSchemaStatVisitor(druidType);
                stmt.accept(visitor);
                Map<TableStat.Name, TableStat> map = visitor.getTables();
                if (map != null) {
                    for (TableStat.Name name : map.keySet()) {
                        String raw = name.getName();
                        if (raw != null && !raw.isBlank() && !raw.equalsIgnoreCase("dual")) {
                            tables.add(raw.replace("`", "").replace("\"", "").trim());
                        }
                    }
                }
            }
            return tables;
        } catch (Exception e) {
            return Collections.emptySet();
        }
    }

    /**
     * 定时自动回收已到期的临时查询授权（每 60 秒扫描一次）。
     */
    @Scheduled(fixedDelay = 60000L)
    public int sweepExpiredRequests() {
        try {
            return requestMapper.update(null, new UpdateWrapper<QueryAccessRequest>()
                    .eq("status", "APPROVED")
                    .lt("expires_at", new Date())
                    .set("status", "EXPIRED")
                    .set("updated_at", new Date()));
        } catch (Exception e) {
            log.debug("Sweep expired query access requests skipped: {}", e.getMessage());
            return 0;
        }
    }

    private List<String> normalizeTables(List<String> raw) {
        if (raw == null) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String item : raw) {
            if (item == null) continue;
            for (String tok : item.split("[,，;\\s]+")) {
                String clean = tok.trim().replace("`", "").replace("\"", "");
                if (!clean.isEmpty() && !out.contains(clean)) {
                    out.add(clean);
                }
            }
        }
        return out;
    }

    private String writeJson(List<String> list) {
        try {
            return objectMapper.writeValueAsString(list);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<String> readJson(String raw) {
        if (raw == null || raw.isBlank()) return Collections.emptyList();
        try {
            List<String> list = objectMapper.readValue(raw, STRING_LIST_TYPE);
            return list != null ? list : Collections.emptyList();
        } catch (Exception e) {
            return normalizeTables(List.of(raw));
        }
    }

    private String resolveTenant() {
        String t = TenantContextHolder.getTenantId();
        return (t == null || t.isBlank() || "public".equalsIgnoreCase(t)) ? "1" : t.trim();
    }
}
