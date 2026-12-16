package com.wmdb.service;

import com.wmdb.model.DbInstance;
import com.wmdb.model.QueryAccessRequest;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.utils.InstanceExecConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.*;

/**
 * 表结构感知 AI 上下文加载器（F9）
 * <p>
 * 仅加载当前登录用户拥有访问权限的目标实例/库表结构（严格尊重实例资源组权限与 F2 库表级临时查询授权），
 * 生成紧凑安全的表结构上下文注入 LLM 提示词，使 Text2SQL 与优化建议精确命中真实表名与字段名。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiSchemaContextService {

    private static final int MAX_TABLES = 30;
    private static final int MAX_CONTEXT_CHARS = 6000;

    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final PrivilegeGuard privilegeGuard;

    @Autowired(required = false)
    private QueryAccessService queryAccessService;

    public String loadPermittedSchemaContext(SysUser user, Long instanceId, String dbName, List<String> focusTables) {
        if (user == null || instanceId == null || dbName == null || dbName.isBlank()) {
            return "";
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String safeDb = JdbcUrlSecurityValidator.validateDbName(dbName);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());

        // 若该实例开启 F2 精细表级授权且当前用户非管理员/DBA，仅允许读取已获授权的表结构
        Set<String> allowedTableFilter = resolvePermittedTables(user, instance, safeDb);
        if (allowedTableFilter != null && allowedTableFilter.isEmpty()) {
            return "";
        }

        Set<String> requestedLower = new HashSet<>();
        if (focusTables != null) {
            for (String t : focusTables) {
                if (t != null && !t.isBlank()) requestedLower.add(t.trim().toLowerCase(Locale.ROOT));
            }
        }

        String rawUrl = (instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().isBlank())
                ? instance.getReadOnlyJdbcUrl().trim() : instance.getJdbcUrl();
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, rawUrl, safeDb);
        String password = dbInstanceService.resolvePassword(instance);

        StringBuilder sb = new StringBuilder();
        sb.append("目标数据库引擎: ").append(dbType).append("，数据库: ").append(safeDb).append("\n");
        sb.append("用户有权限查看的真实表结构如下：\n");

        int tablesIncluded = 0;
        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, 10)) {
            DatabaseMetaData md = conn.getMetaData();
            String catalog = ("mysql".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) ? safeDb : conn.getCatalog();
            String schemaPattern = ("mysql".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) ? null : safeDb;

            List<String> tableNames = new ArrayList<>();
            try (ResultSet rs = md.getTables(catalog, schemaPattern, "%", new String[]{"TABLE"})) {
                while (rs.next()) {
                    String tbl = rs.getString("TABLE_NAME");
                    if (tbl == null || tbl.isBlank()) continue;
                    String lower = tbl.toLowerCase(Locale.ROOT);
                    if (allowedTableFilter != null && !allowedTableFilter.contains(lower)) continue;
                    if (!requestedLower.isEmpty() && !requestedLower.contains(lower)) continue;
                    tableNames.add(tbl);
                    if (tableNames.size() >= MAX_TABLES) break;
                }
            }
            for (String tbl : tableNames) {
                StringBuilder tblLine = new StringBuilder("- 表 ").append(tbl).append(" (");
                int colCount = 0;
                try (ResultSet crs = md.getColumns(catalog, schemaPattern, tbl, "%")) {
                    while (crs.next()) {
                        if (colCount > 0) tblLine.append(", ");
                        String colName = crs.getString("COLUMN_NAME");
                        String typeName = crs.getString("TYPE_NAME");
                        String remarks = crs.getString("REMARKS");
                        tblLine.append(colName).append(' ').append(typeName);
                        if (remarks != null && !remarks.isBlank()) {
                            tblLine.append(" /*").append(remarks.replaceAll("[\\r\\n]+", " ").trim()).append("*/");
                        }
                        colCount++;
                        if (colCount >= 30) break;
                    }
                }
                tblLine.append(")\n");
                if (sb.length() + tblLine.length() > MAX_CONTEXT_CHARS) break;
                sb.append(tblLine);
                tablesIncluded++;
            }
        } catch (Exception e) {
            log.warn("Load AI schema context failed for inst #{} db {}: {}", instanceId, safeDb, e.getMessage());
            return "";
        }
        return tablesIncluded > 0 ? sb.toString() : "";
    }

    private Set<String> resolvePermittedTables(SysUser user, DbInstance instance, String dbName) {
        InstanceExecConfig cfg = InstanceExecConfig.parse(instance);
        if (!Boolean.TRUE.equals(cfg.getRequireTableQueryGrant())) {
            return null; // null = 全库可访问
        }
        if (privilegeGuard != null && privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA")) {
            return null;
        }
        if (queryAccessService == null) {
            return Collections.emptySet();
        }
        List<QueryAccessRequest> grants = queryAccessService.listActiveGrantsForUser(user.getUsername(), instance.getId(), null);
        Set<String> allowed = new HashSet<>();
        for (QueryAccessRequest g : grants) {
            String gDb = g.getDbName() != null ? g.getDbName().trim() : "";
            if (!"*".equals(gDb) && !gDb.equalsIgnoreCase(dbName)) continue;
            String raw = g.getTableNames() != null ? g.getTableNames() : "";
            String clean = raw.replace("[", "").replace("]", "").replace("\"", "").replace("'", "");
            for (String tok : clean.split("[,;\\s]+")) {
                if ("*".equals(tok.trim())) return null;
                if (!tok.trim().isEmpty()) allowed.add(tok.trim().toLowerCase(Locale.ROOT));
            }
        }
        return allowed;
    }
}
