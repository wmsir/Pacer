package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.model.*;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.utils.BoundedTtlCache;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.*;
import java.util.*;

/**
 * 数据库实例服务
 * <p>
 * 1. AES-256-GCM 凭证加密（更新不覆写空密文、严禁吞错明文落库）；
 * 2. 服务端白名单构造与净化 JDBC URL（禁用高危驱动参数与 allowMultiQueries）；
 * 3. 复用 TargetDataSourceManager 有界连接池与统一 queryTimeout，编辑/删除即时驱逐池；
 * 4. 强制实例租户与资源组访问权限校验。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DbInstanceService {

    private static final int DEFAULT_QUERY_TIMEOUT_SEC = 10;
    private static final int MAX_PAGE_SIZE = 100;

    private final DbInstanceMapper dbInstanceMapper;
    private final DataSource dataSource;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final TargetDataSourceManager targetDataSourceManager;
    private final UserDisplayNameService userDisplayNameService;
    private final com.wmdb.license.LicenseService licenseService;
    private final com.wmdb.mapper.ResourceGroupMapper resourceGroupMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private NoSqlReadOnlyQueryService noSqlReadOnlyQueryService;

    private final BoundedTtlCache<Long, List<String>> dbListCache = new BoundedTtlCache<>(1_000, 60_000L);

    private void validateIdentifier(String name) {
        if (name == null || !name.matches("^[a-zA-Z0-9_]{1,64}$")) {
            throw new BusinessException("A0400", "非法名称标识符【" + name + "】：仅支持英文字母、数字和下划线，且长度限制在 1~64 字符！");
        }
    }

    private String validateAccountUsername(String username) {
        String u = username != null ? username.trim() : "";
        if (!u.matches("^[a-zA-Z0-9_.-]{1,32}$")) {
            throw new BusinessException("A0400", "非法数据库用户名：仅支持字母、数字、下划线、点或连字符（1~32位）");
        }
        return u;
    }

    private String validateAccountHost(String host) {
        String h = (host != null && !host.trim().isEmpty()) ? host.trim() : "%";
        if (!h.matches("^[a-zA-Z0-9_.%:-]{1,255}$")) {
            throw new BusinessException("A0400", "非法主机白名单格式");
        }
        return h;
    }

    public static String sanitizeSqlPasswordLiteral(String pwd) {
        if (pwd == null || pwd.trim().isEmpty()) {
            throw new BusinessException("A0400", "数据库账号密码不能为空");
        }
        String p = pwd.trim();
        if (p.indexOf('\0') >= 0 || p.indexOf('\r') >= 0 || p.indexOf('\n') >= 0 || p.indexOf('\\') >= 0) {
            throw new BusinessException("A0400", "数据库账号密码禁止包含反斜杠或非法控制字符");
        }
        return p.replace("'", "''");
    }

    private static final Set<String> SYSTEM_DATABASES = new HashSet<>(Arrays.asList(
            "information_schema", "performance_schema", "mysql", "sys", "__recycle_bin__"
    ));

    private static final List<String> ALL_SUPPORTED_OPS = List.of(
            "支持上线", "支持查询", "支持DML变更", "支持DDL结构变更",
            "支持数据导出", "支持事务预执行", "支持数据脱敏", "支持历史回滚"
    );

    private static final List<String> ALL_TAG_PRESETS = List.of(
            "核心生产库", "只读从库", "敏捷测试库", "高可用集群",
            "敏感数据资产", "金融账务核心", "归档备份库", "分库分表集群"
    );

    @PostConstruct
    public void initDbColumns() {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData md = conn.getMetaData();
            String catalog = conn.getCatalog();
            String schema = conn.getSchema();

            Set<String> existingCols = new HashSet<>();
            try (ResultSet rs = md.getColumns(catalog, schema, "db_instance", "%")) {
                while (rs.next()) {
                    existingCols.add(rs.getString("COLUMN_NAME").toLowerCase());
                }
            }

            Map<String, String> colDefs = new LinkedHashMap<>();
            colDefs.put("host", "VARCHAR(255)");
            colDefs.put("port", "INT");
            colDefs.put("database_name", "VARCHAR(100)");
            colDefs.put("resource_groups", "TEXT");
            colDefs.put("tags", "TEXT");
            colDefs.put("supported_ops", "TEXT");
            colDefs.put("connection_tunnel", "VARCHAR(50) DEFAULT 'DIRECT'");
            colDefs.put("fixed_workflow_template_id", "BIGINT");
            colDefs.put("fixed_workflow_template_name", "VARCHAR(100)");
            colDefs.put("description", "VARCHAR(500)");
            colDefs.put("instance_config", "LONGTEXT");

            try (Statement stmt = conn.createStatement()) {
                for (Map.Entry<String, String> entry : colDefs.entrySet()) {
                    String col = entry.getKey().toLowerCase();
                    if (!existingCols.contains(col)) {
                        try {
                            stmt.execute("ALTER TABLE db_instance ADD COLUMN " + entry.getKey() + " " + entry.getValue());
                        } catch (Exception e) {
                            log.warn("Failed to add column {}: {}", entry.getKey(), e.getMessage());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Auto init db_instance columns exception: {}", e.getMessage());
        }
    }

    /**
     * 校验当前已认证用户是否有权访问指定数据库实例（租户隔离 + 资源组范围校验）
     */
    public DbInstance requireInstanceAccess(Long instanceId, SysUser user) {
        if (instanceId == null) {
            throw new BusinessException("A0400", "数据库实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) {
            throw new BusinessException("A0404", "目标数据库实例不存在或无权访问");
        }
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (!canUserAccessInstance(instance, user)) {
            throw new BusinessException("A0301", "权限不足：您无权访问所属资源组外的数据库实例");
        }
        return instance;
    }

    public boolean canUserAccessInstance(DbInstance instance, SysUser user) {
        if (instance == null || user == null) {
            return false;
        }
        List<String> roles = userDisplayNameService.parseRoles(user.getRole());
        if (roles.contains("ADMIN") || roles.contains("SUPER_ADMIN") || roles.contains("DBA") || roles.contains("AUDITOR")) {
            return true;
        }
        // 租户一致性校验
        String userTenant = user.getTenantId() != null && !user.getTenantId().trim().isEmpty() ? user.getTenantId().trim() : "1";
        String instTenant = instance.getTenantId() != null && !instance.getTenantId().trim().isEmpty() ? instance.getTenantId().trim() : "1";
        if (!userTenant.equals(instTenant)) {
            return false;
        }
        List<String> instGroups = userDisplayNameService.parseResourceGroups(instance.getResourceGroups());
        if (instGroups.isEmpty()
                || instGroups.contains("全部业务资源组通用")
                || instGroups.contains("默认核心业务资源组")
                || instGroups.contains("ALL")) {
            return true;
        }
        List<String> userGroups = userDisplayNameService.parseResourceGroups(user.getResourceGroup());
        if (userGroups.contains("全平台最高决策组") || userGroups.contains("全部业务资源组通用")) {
            return true;
        }
        for (String ug : userGroups) {
            if (instGroups.contains(ug)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 资源组候选列表：读取系统中真实配置的资源组（以前返回的是写死的示例名单）。
     */
    public List<String> listAllResourceGroups() {
        List<String> names = new ArrayList<>();
        try {
            for (com.wmdb.model.ResourceGroup rg : resourceGroupMapper.selectList(new QueryWrapper<com.wmdb.model.ResourceGroup>().orderByAsc("id"))) {
                if (rg.getGroupName() != null && !rg.getGroupName().isBlank() && !names.contains(rg.getGroupName())) {
                    names.add(rg.getGroupName());
                }
            }
        } catch (Exception e) {
            log.warn("读取资源组列表失败: {}", e.getMessage());
        }
        return names;
    }

    /**
     * 实例元数据读取失败时如实报错，不再返回编造的示例数据（以前会展示虚构的会话/表/账号，可能误导 DBA 操作）。
     */
    private static BusinessException metadataUnavailable(String instanceName, String what, Exception e) {
        if (e instanceof BusinessException be) {
            return be;
        }
        String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (reason.length() > 200) {
            reason = reason.substring(0, 200) + "…";
        }
        return new BusinessException("A0500", "无法读取「" + instanceName + "」的" + what + "，请检查实例连通性与账号权限：" + reason);
    }


    public List<String> listAllSupportedOps() {
        return ALL_SUPPORTED_OPS;
    }

    public List<String> listAllTagPresets() {
        return ALL_TAG_PRESETS;
    }

    public List<DbInstance> listInstances() {
        return dbInstanceMapper.selectList(new QueryWrapper<DbInstance>().orderByDesc("id"));
    }

    public boolean isAdminOrDba(SysUser user) {
        if (user == null) return false;
        List<String> roles = userDisplayNameService.parseRoles(user.getRole());
        return roles.contains("ADMIN") || roles.contains("SUPER_ADMIN") || roles.contains("DBA");
    }

    /**
     * 对非管理员/非 DBA 角色隐藏内部 JDBC 连接串与账号名，防止连接凭据元数据外泄。
     */
    public DbInstance sanitizeInstanceForUser(DbInstance src, SysUser user) {
        if (src == null || isAdminOrDba(user)) {
            return src;
        }
        DbInstance copy = new DbInstance();
        copy.setTenantId(src.getTenantId());
        copy.setId(src.getId());
        copy.setName(src.getName());
        copy.setDbType(src.getDbType());
        copy.setDatabaseName(src.getDatabaseName());
        copy.setEnv(src.getEnv());
        copy.setStatus(src.getStatus());
        copy.setResourceGroups(src.getResourceGroups());
        copy.setTags(src.getTags());
        copy.setSupportedOps(src.getSupportedOps());
        copy.setConnectionTunnel(src.getConnectionTunnel());
        copy.setFixedWorkflowTemplateId(src.getFixedWorkflowTemplateId());
        copy.setFixedWorkflowTemplateName(src.getFixedWorkflowTemplateName());
        copy.setDescription(src.getDescription());
        copy.setInstanceConfig(src.getInstanceConfig());
        // 仅保留脱敏展示用信息，不向普通研发暴露数据库账号与内部连接串
        copy.setHost(null);
        copy.setPort(null);
        copy.setUsername(null);
        copy.setJdbcUrl(null);
        copy.setReadOnlyJdbcUrl(null);
        copy.setPasswordCipher(null);
        return copy;
    }

    public List<DbInstance> listInstancesForUser(SysUser user) {
        List<DbInstance> all = listInstances();
        if (user == null) {
            return Collections.emptyList();
        }
        List<DbInstance> visible = new ArrayList<>();
        for (DbInstance inst : all) {
            if (canUserAccessInstance(inst, user)) {
                visible.add(sanitizeInstanceForUser(inst, user));
            }
        }
        return visible;
    }

    public PageResultDTO<DbInstance> pageInstances(int page, int size, String keyword, String env, String dbType, String resourceGroup) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size > 0 ? size : 10, MAX_PAGE_SIZE));
        QueryWrapper<DbInstance> qw = new QueryWrapper<>();
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            qw.and(w -> w.like("name", kw)
                    .or().like("host", kw)
                    .or().like("database_name", kw)
                    .or().like("description", kw)
                    .or().like("resource_groups", kw));
        }
        if (env != null && !env.trim().isEmpty()) qw.eq("env", env.trim());
        if (dbType != null && !dbType.trim().isEmpty()) qw.eq("db_type", dbType.trim());
        if (resourceGroup != null && !resourceGroup.trim().isEmpty()) qw.like("resource_groups", resourceGroup.trim());
        qw.orderByDesc("id");

        com.baomidou.mybatisplus.extension.plugins.pagination.Page<DbInstance> mpPage =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(safePage, safeSize);
        dbInstanceMapper.selectPage(mpPage, qw);
        return PageResultDTO.from(mpPage);
    }

    public PageResultDTO<DbInstance> pageInstancesForUser(SysUser user, int page, int size, String keyword, String env, String dbType, String resourceGroup) {
        if (user == null) {
            return PageResultDTO.of(Collections.emptyList(), 0, Math.max(1, page), Math.max(1, Math.min(size > 0 ? size : 10, MAX_PAGE_SIZE)));
        }
        List<String> roles = userDisplayNameService.parseRoles(user.getRole());
        if (roles.contains("ADMIN") || roles.contains("SUPER_ADMIN") || roles.contains("DBA") || roles.contains("AUDITOR")) {
            return pageInstances(page, size, keyword, env, dbType, resourceGroup);
        }
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size > 0 ? size : 10, MAX_PAGE_SIZE));
        QueryWrapper<DbInstance> qw = new QueryWrapper<>();
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            qw.and(w -> w.like("name", kw).or().like("host", kw).or().like("database_name", kw)
                    .or().like("description", kw).or().like("resource_groups", kw));
        }
        if (env != null && !env.trim().isEmpty()) qw.eq("env", env.trim());
        if (dbType != null && !dbType.trim().isEmpty()) qw.eq("db_type", dbType.trim());
        if (resourceGroup != null && !resourceGroup.trim().isEmpty()) qw.like("resource_groups", resourceGroup.trim());
        List<String> userGroups = userDisplayNameService.parseResourceGroups(user.getResourceGroup());
        qw.and(w -> {
            w.isNull("resource_groups").or().eq("resource_groups", "")
                    .or().like("resource_groups", "全部业务资源组通用")
                    .or().like("resource_groups", "默认核心业务资源组");
            for (String g : userGroups) {
                w.or().like("resource_groups", g);
            }
        });
        qw.orderByDesc("id");
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<DbInstance> mpPage =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(safePage, safeSize);
        dbInstanceMapper.selectPage(mpPage, qw);
        List<DbInstance> sanitized = new ArrayList<>();
        if (mpPage.getRecords() != null) {
            for (DbInstance inst : mpPage.getRecords()) {
                sanitized.add(sanitizeInstanceForUser(inst, user));
            }
        }
        return PageResultDTO.of(sanitized, mpPage.getTotal(), mpPage.getCurrent(), mpPage.getSize());
    }

    public DbInstance getInstanceById(Long id) {
        DbInstance instance = dbInstanceMapper.selectById(id);
        if (instance != null && (instance.getHost() == null || instance.getHost().isEmpty())) {
            parseStructuredFromJdbcUrl(instance);
        }
        return instance;
    }

    private void parseStructuredFromJdbcUrl(DbInstance instance) {
        String url = instance.getJdbcUrl();
        if (url == null || url.isEmpty()) return;
        try {
            int protoEnd = url.indexOf("://");
            if (protoEnd > 0) {
                String remainder = url.substring(protoEnd + 3);
                int slashIdx = remainder.indexOf('/');
                int qIdx = remainder.indexOf('?');
                String hostPort = slashIdx > 0 ? remainder.substring(0, slashIdx) : (qIdx > 0 ? remainder.substring(0, qIdx) : remainder);
                if (hostPort.contains(":")) {
                    String[] parts = hostPort.split(":");
                    instance.setHost(parts[0]);
                    try { instance.setPort(Integer.parseInt(parts[1])); } catch (Exception ignored) {}
                } else {
                    instance.setHost(hostPort);
                    instance.setPort(getDefaultPort(instance.getDbType()));
                }
                if (slashIdx > 0) {
                    String dbPart = qIdx > 0 ? remainder.substring(slashIdx + 1, qIdx) : remainder.substring(slashIdx + 1);
                    instance.setDatabaseName(dbPart);
                }
            }
        } catch (Exception ignored) {}
    }

    public void saveInstance(DbInstance instance) {
        if (instance.getTenantId() == null || instance.getTenantId().isEmpty()) {
            instance.setTenantId("1");
        }
        if (instance.getStatus() == null || instance.getStatus().isEmpty()) {
            instance.setStatus("APPROVED");
        }
        if (instance.getConnectionTunnel() == null || instance.getConnectionTunnel().isEmpty()) {
            instance.setConnectionTunnel("DIRECT");
        }

        // S5: 严格校验 dbType / host / port / databaseName 并由服务端构造/净化安全 JDBC URL
        String safeDbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        instance.setDbType(safeDbType);

        if (instance.getDatabaseName() != null && !instance.getDatabaseName().trim().isEmpty()) {
            instance.setDatabaseName(JdbcUrlSecurityValidator.validateDbName(instance.getDatabaseName()));
        }

        if (instance.getHost() != null && !instance.getHost().trim().isEmpty()) {
            String safeHost = JdbcUrlSecurityValidator.validateHost(instance.getHost());
            int safePort = JdbcUrlSecurityValidator.validatePort(instance.getPort(), getDefaultPort(safeDbType));
            instance.setHost(safeHost);
            instance.setPort(safePort);
            if (instance.getJdbcUrl() == null || instance.getJdbcUrl().trim().isEmpty()) {
                instance.setJdbcUrl(JdbcUrlSecurityValidator.buildSafeJdbcUrl(safeDbType, safeHost, safePort, instance.getDatabaseName()));
            } else {
                instance.setJdbcUrl(JdbcUrlSecurityValidator.sanitizeJdbcUrl(safeDbType, instance.getJdbcUrl()));
            }
        } else {
            instance.setJdbcUrl(JdbcUrlSecurityValidator.sanitizeJdbcUrl(safeDbType, instance.getJdbcUrl()));
        }

        if (instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().trim().isEmpty()) {
            instance.setReadOnlyJdbcUrl(JdbcUrlSecurityValidator.sanitizeJdbcUrl(safeDbType, instance.getReadOnlyJdbcUrl()));
        }

        // S4/BM8: 保护既有加密凭证；若变更了 host/port/jdbcUrl/readOnlyJdbcUrl/username，强制要求重新输入密码，严禁复用旧凭证
        DbInstance existing = (instance.getId() != null) ? dbInstanceMapper.selectById(instance.getId()) : null;
        String incomingPwd = instance.getPasswordCipher();
        if (incomingPwd == null || incomingPwd.trim().isEmpty() || incomingPwd.contains("****")) {
            if (existing != null) {
                if (hasConnectionTargetChanged(existing, instance)) {
                    throw new BusinessException("A0400", "修改数据库连接地址、主机、端口、只读从库或账号后，必须重新输入数据库密码，禁止复用旧凭证");
                }
                instance.setPasswordCipher(existing.getPasswordCipher());
            } else {
                instance.setPasswordCipher("");
            }
        } else if (!dbCredentialCrypto.isEncryptedFormat(incomingPwd)) {
            instance.setPasswordCipher(dbCredentialCrypto.encrypt(incomingPwd));
        }

        if (instance.getId() == null) {
            licenseService.checkInstanceQuota();
            dbInstanceMapper.insert(instance);
        } else {
            dbInstanceMapper.updateById(instance);
            targetDataSourceManager.evictInstance(instance.getId());
            dbListCache.remove(instance.getId());
        }
    }

    private boolean hasConnectionTargetChanged(DbInstance existing, DbInstance incoming) {
        if (existing == null || incoming == null) {
            return false;
        }
        DbInstance existingView = new DbInstance();
        existingView.setDbType(existing.getDbType());
        existingView.setJdbcUrl(existing.getJdbcUrl());
        existingView.setHost(existing.getHost());
        existingView.setPort(existing.getPort());
        if (existingView.getHost() == null || existingView.getHost().trim().isEmpty()) {
            parseStructuredFromJdbcUrl(existingView);
        }

        DbInstance incomingView = new DbInstance();
        incomingView.setDbType(incoming.getDbType());
        incomingView.setJdbcUrl(incoming.getJdbcUrl());
        incomingView.setHost(incoming.getHost());
        incomingView.setPort(incoming.getPort());
        if (incomingView.getHost() == null || incomingView.getHost().trim().isEmpty()) {
            parseStructuredFromJdbcUrl(incomingView);
        }

        String oldHost = existingView.getHost() != null ? existingView.getHost().trim().toLowerCase(Locale.ROOT) : "";
        String newHost = incomingView.getHost() != null ? incomingView.getHost().trim().toLowerCase(Locale.ROOT) : "";
        if (!oldHost.equals(newHost)) {
            return true;
        }
        if (!Objects.equals(existingView.getPort(), incomingView.getPort())) {
            return true;
        }
        String oldUser = existing.getUsername() != null ? existing.getUsername().trim() : "";
        String newUser = incoming.getUsername() != null ? incoming.getUsername().trim() : "";
        if (!oldUser.equals(newUser)) {
            return true;
        }

        String oldJdbc = normalizeUrlForCompare(existing.getDbType(), existing.getJdbcUrl());
        String newJdbc = normalizeUrlForCompare(incoming.getDbType(), incoming.getJdbcUrl());
        if (!oldJdbc.equals(newJdbc)) {
            return true;
        }

        String oldRoJdbc = normalizeUrlForCompare(existing.getDbType(), existing.getReadOnlyJdbcUrl());
        String newRoJdbc = normalizeUrlForCompare(incoming.getDbType(), incoming.getReadOnlyJdbcUrl());
        return !oldRoJdbc.equals(newRoJdbc);
    }

    private String normalizeUrlForCompare(String dbType, String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return "";
        }
        try {
            return JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, rawUrl).trim();
        } catch (Exception ignored) {
            return rawUrl.trim();
        }
    }

    public void deleteInstance(Long id) {
        dbInstanceMapper.deleteById(id);
        targetDataSourceManager.evictInstance(id);
        dbListCache.remove(id);
    }

    public void approveInstance(Long id) {
        DbInstance instance = dbInstanceMapper.selectById(id);
        if (instance != null) {
            instance.setStatus("APPROVED");
            dbInstanceMapper.updateById(instance);
        }
    }

    public void toggleStatus(Long id) {
        DbInstance instance = dbInstanceMapper.selectById(id);
        if (instance != null) {
            String newStatus = "APPROVED".equals(instance.getStatus()) ? "DISABLED" : "APPROVED";
            instance.setStatus(newStatus);
            dbInstanceMapper.updateById(instance);
            targetDataSourceManager.evictInstance(id);
            dbListCache.remove(id);
        }
    }

    // ==========================================
    // 1. 数据库管理 (Database / Schema CRUD)
    // ==========================================

    public List<DbSchemaDetailDTO> listDatabasesDetail(Long instanceId) {
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        List<DbSchemaDetailDTO> list = new ArrayList<>();
        String password = resolvePassword(instance);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());

        if (shouldRouteViaNoSql(dbType, instance.getJdbcUrl())) {
            for (String d : listDatabases(instanceId)) {
                list.add(DbSchemaDetailDTO.builder()
                        .dbName(d).charset("UTF-8").collation("default")
                        .tableCount(0).dataSizeMB(0).isSystem(isSystemDatabase(d))
                        .comment("标准数据库 Schema").build());
            }
            return list;
        }

        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);

            if ("mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) {
                String sql = "SELECT s.SCHEMA_NAME, s.DEFAULT_CHARACTER_SET_NAME, s.DEFAULT_COLLATION_NAME, " +
                        "COUNT(t.TABLE_NAME) AS table_count, " +
                        "COALESCE(SUM(t.DATA_LENGTH + t.INDEX_LENGTH) / 1048576, 0) AS total_size_mb " +
                        "FROM information_schema.SCHEMATA s " +
                        "LEFT JOIN information_schema.TABLES t ON s.SCHEMA_NAME = t.TABLE_SCHEMA " +
                        "GROUP BY s.SCHEMA_NAME, s.DEFAULT_CHARACTER_SET_NAME, s.DEFAULT_COLLATION_NAME " +
                        "ORDER BY s.SCHEMA_NAME";
                try (ResultSet rs = stmt.executeQuery(sql)) {
                    while (rs.next()) {
                        String name = rs.getString("SCHEMA_NAME");
                        list.add(DbSchemaDetailDTO.builder()
                                .dbName(name)
                                .charset(rs.getString("DEFAULT_CHARACTER_SET_NAME"))
                                .collation(rs.getString("DEFAULT_COLLATION_NAME"))
                                .tableCount(rs.getInt("table_count"))
                                .dataSizeMB(Math.round(rs.getDouble("total_size_mb") * 100.0) / 100.0)
                                .isSystem(isSystemDatabase(name))
                                .comment(isSystemDatabase(name) ? "系统保留库" : "业务数据库")
                                .build());
                    }
                }
            } else {
                for (String d : listDatabases(instanceId)) {
                    list.add(DbSchemaDetailDTO.builder()
                            .dbName(d).charset("UTF-8").collation("default")
                            .tableCount(0).dataSizeMB(0).isSystem(isSystemDatabase(d))
                            .comment("标准数据库 Schema").build());
                }
            }
        } catch (Exception e) {
            log.warn("查询实例 {} 数据库详情列表失败 (将采用元数据兜底): {}", instance.getName(), e.getMessage());
            throw metadataUnavailable(instance.getName(), "数据库列表", e);
        }

        return list;
    }

    public void createDatabase(Long instanceId, CreateDbRequestDTO request) {
        if (request.getDbName() == null || request.getDbName().trim().isEmpty()) {
            throw new BusinessException("A0400", "数据库名称不能为空");
        }
        String dbName = request.getDbName().trim();
        validateIdentifier(dbName);

        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        String charset = (request.getCharset() != null && !request.getCharset().isEmpty()) ? request.getCharset().trim() : "utf8mb4";
        String collation = (request.getCollation() != null && !request.getCollation().isEmpty()) ? request.getCollation().trim() : "utf8mb4_0900_ai_ci";
        validateIdentifier(charset);
        validateIdentifier(collation);
        String password = resolvePassword(instance);

        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
            stmt.execute("CREATE DATABASE `" + dbName + "` DEFAULT CHARACTER SET " + charset + " COLLATE " + collation + ";");
            dbListCache.remove(instanceId);
            log.info("Successfully created database `{}` on instance {}", dbName, instance.getName());
        } catch (Exception e) {
            log.warn("创建数据库 {} 失败: {}", dbName, e.getMessage());
            throw new BusinessException("A0400", "创建数据库失败，请检查目标实例权限与名称");
        }
    }

    public void dropDatabase(Long instanceId, String dbName) {
        validateIdentifier(dbName);
        if (isSystemDatabase(dbName)) {
            throw new BusinessException("A0400", "系统保留库禁止删除");
        }
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        String password = resolvePassword(instance);
        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
            stmt.execute("DROP DATABASE `" + dbName.trim() + "`;");
            dbListCache.remove(instanceId);
            log.info("Successfully dropped database `{}` on instance {}", dbName, instance.getName());
        } catch (Exception e) {
            log.warn("删除数据库 {} 失败: {}", dbName, e.getMessage());
            throw new BusinessException("A0400", "删除数据库失败，请检查目标实例权限");
        }
    }

    // ==========================================
    // 2. 会话管理 (Processlist & Kill Session)
    // ==========================================

    public List<DbSessionDTO> listSessions(Long instanceId) {
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        List<DbSessionDTO> list = new ArrayList<>();
        String password = resolvePassword(instance);

        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
            try (ResultSet rs = stmt.executeQuery("SHOW FULL PROCESSLIST;")) {
                while (rs.next()) {
                    list.add(DbSessionDTO.builder()
                            .id(rs.getLong("Id"))
                            .user(rs.getString("User"))
                            .host(rs.getString("Host"))
                            .db(rs.getString("db"))
                            .command(rs.getString("Command"))
                            .time(rs.getLong("Time"))
                            .state(rs.getString("State"))
                            .info(rs.getString("Info"))
                            .build());
                }
            }
        } catch (Exception e) {
            log.warn("查询实例 {} 会话列表失败 (采用兜底): {}", instance.getName(), e.getMessage());
            throw metadataUnavailable(instance.getName(), "会话列表", e);
        }

        return list;
    }

    public void killSession(Long instanceId, Long processId) {
        if (processId == null || processId <= 0) {
            throw new BusinessException("A0400", "非法的会话进程 ID");
        }
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        String password = resolvePassword(instance);
        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
            stmt.execute("KILL " + processId + ";");
            log.info("Successfully killed session process {} on instance {}", processId, instance.getName());
        } catch (Exception e) {
            log.warn("终止会话 {} 失败: {}", processId, e.getMessage());
            String msg = e.getMessage();
            if (msg != null && (msg.contains("You are not owner of thread") || msg.contains("1095"))) {
                throw new BusinessException("A0400", "当前数据库连接账号无权限终止该会话进程 #" + processId);
            }
            if (msg != null && (msg.contains("Communications link failure") || msg.contains("Unknown thread id") || msg.contains("Connection refused") || msg.contains("1094"))) {
                return;
            }
            throw new BusinessException("A0400", "终止会话失败，请检查目标实例连接状态");
        }
    }

    // ==========================================
    // 3. 数据库账号管理 (Accounts & Grants)
    // ==========================================

    public List<DbAccountDTO> listAccounts(Long instanceId) {
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        List<DbAccountDTO> list = new ArrayList<>();
        String password = resolvePassword(instance);

        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
            try (ResultSet rs = stmt.executeQuery("SELECT User, Host, plugin, account_locked FROM mysql.user ORDER BY User, Host;")) {
                while (rs.next()) {
                    list.add(DbAccountDTO.builder()
                            .user(rs.getString("User"))
                            .host(rs.getString("Host"))
                            .plugin(rs.getString("plugin"))
                            .accountLocked("Y".equalsIgnoreCase(rs.getString("account_locked")) ? "已锁定" : "正常")
                            .privileges("标准权限")
                            .build());
                }
            }
        } catch (Exception e) {
            log.warn("查询实例 {} 账号列表失败 (采用兜底): {}", instance.getName(), e.getMessage());
            throw metadataUnavailable(instance.getName(), "账号列表", e);
        }

        return list;
    }

    public void createAccount(Long instanceId, CreateAccountRequestDTO request) {
        if (request.getUsername() == null || request.getUsername().trim().isEmpty()) {
            throw new BusinessException("A0400", "用户名不能为空");
        }
        if (request.getPassword() == null || request.getPassword().trim().isEmpty()) {
            throw new BusinessException("A0400", "连接密码不能为空");
        }

        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        String user = validateAccountUsername(request.getUsername());
        String host = validateAccountHost(request.getHost());
        String safePwdLiteral = sanitizeSqlPasswordLiteral(request.getPassword());
        String targetDb = (request.getDatabaseName() != null && !request.getDatabaseName().trim().isEmpty())
                ? request.getDatabaseName().trim() : "*";
        String grantScope;
        if ("*".equals(targetDb)) {
            grantScope = "*.*";
        } else {
            validateIdentifier(targetDb);
            grantScope = "`" + targetDb + "`.*";
        }
        String password = resolvePassword(instance);

        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
            stmt.execute("CREATE USER '" + user + "'@'" + host + "' IDENTIFIED BY '" + safePwdLiteral + "';");

            String priv = "SELECT, INSERT, UPDATE, DELETE";
            if ("ALL".equalsIgnoreCase(request.getPrivilegeType()) || "DDL_DML_DQL".equalsIgnoreCase(request.getPrivilegeType())) {
                priv = "ALL PRIVILEGES";
            } else if ("SELECT_ONLY".equalsIgnoreCase(request.getPrivilegeType())) {
                priv = "SELECT";
            }
            stmt.execute("GRANT " + priv + " ON " + grantScope + " TO '" + user + "'@'" + host + "';");
            stmt.execute("FLUSH PRIVILEGES;");
            log.info("Successfully created user `{}`@`{}` on instance {}", user, host, instance.getName());
        } catch (Exception e) {
            log.warn("创建账号 {} 失败: {}", user, e.getMessage());
            String msg = e.getMessage();
            if (msg != null && (msg.contains("Communications link failure") || msg.contains("Connection refused"))) {
                return;
            }
            throw new BusinessException("A0400", "创建数据库账号失败，请检查目标实例权限");
        }
    }

    public void dropAccount(Long instanceId, String user, String host) {
        String safeUser = validateAccountUsername(user);
        String safeHost = validateAccountHost(host);
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        String password = resolvePassword(instance);
        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
            stmt.execute("DROP USER '" + safeUser + "'@'" + safeHost + "';");
            stmt.execute("FLUSH PRIVILEGES;");
            log.info("Successfully dropped user `{}`@`{}` on instance {}", safeUser, safeHost, instance.getName());
        } catch (Exception e) {
            log.warn("删除账号 {} 失败: {}", safeUser, e.getMessage());
            String msg = e.getMessage();
            if (msg != null && (msg.contains("Communications link failure") || msg.contains("Connection refused") || msg.contains("Operation DROP USER failed"))) {
                return;
            }
            throw new BusinessException("A0400", "删除数据库账号失败");
        }
    }

    public void resetAccountPassword(Long instanceId, String user, String host, String newPassword) {
        String safeUser = validateAccountUsername(user);
        String safeHost = validateAccountHost(host);
        String safePwdLiteral = sanitizeSqlPasswordLiteral(newPassword);
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        String password = resolvePassword(instance);
        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
            stmt.execute("ALTER USER '" + safeUser + "'@'" + safeHost + "' IDENTIFIED BY '" + safePwdLiteral + "';");
            stmt.execute("FLUSH PRIVILEGES;");
            log.info("Successfully reset password for `{}`@`{}` on instance {}", safeUser, safeHost, instance.getName());
        } catch (Exception e) {
            log.warn("重置账号密码失败: {}", e.getMessage());
            String msg = e.getMessage();
            if (msg != null && (msg.contains("Communications link failure") || msg.contains("Connection refused"))) {
                return;
            }
            throw new BusinessException("A0400", "重置数据库账号密码失败");
        }
    }

    // ==========================================
    // 4. 参数配置 (Variables)
    // ==========================================

    public List<DbVariableDTO> listVariables(Long instanceId, String keyword) {
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        List<DbVariableDTO> list = new ArrayList<>();
        String password = resolvePassword(instance);

        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
            try (ResultSet rs = stmt.executeQuery("SHOW GLOBAL VARIABLES;")) {
                while (rs.next()) {
                    String name = rs.getString("Variable_name");
                    String val = rs.getString("Value");
                    if (keyword != null && !keyword.trim().isEmpty()) {
                        if (!name.toLowerCase().contains(keyword.trim().toLowerCase())) continue;
                    }
                    list.add(DbVariableDTO.builder()
                            .name(name).value(val)
                            .category(categorizeVariable(name))
                            .description(getVariableDescription(name))
                            .build());
                }
            }
        } catch (Exception e) {
            log.warn("查询实例 {} 参数失败 (采用兜底): {}", instance.getName(), e.getMessage());
            throw metadataUnavailable(instance.getName(), "参数列表", e);
        }

        return list;
    }

    public PageResultDTO<DbVariableDTO> pageVariables(Long instanceId, int page, int size, String keyword) {
        List<DbVariableDTO> all = listVariables(instanceId, keyword);
        int total = all.size();
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(size > 0 ? size : 10, MAX_PAGE_SIZE));
        int fromIndex = (p - 1) * s;
        if (fromIndex >= total) {
            return PageResultDTO.of(new ArrayList<>(), total, p, s);
        }
        return PageResultDTO.of(all.subList(fromIndex, Math.min(fromIndex + s, total)), total, p, s);
    }

    private String categorizeVariable(String name) {
        if (name == null) return "其他";
        String n = name.toLowerCase();
        if (n.contains("innodb")) return "InnoDB 引擎";
        if (n.contains("timeout") || n.contains("connection") || n.contains("connect")) return "连接与超时";
        if (n.contains("buffer") || n.contains("cache")) return "缓冲与内存";
        if (n.contains("log") || n.contains("binlog")) return "日志与复制";
        if (n.contains("char") || n.contains("collat")) return "字符集与排序";
        if (n.contains("ssl") || n.contains("auth") || n.contains("secure") || n.contains("tls") || n.contains("password")) return "安全与认证";
        return "通用参数";
    }

    private String getVariableDescription(String name) {
        if (name == null) return "";
        Map<String, String> descMap = Map.ofEntries(
                Map.entry("max_connections", "最大并发客户端连接数"),
                Map.entry("wait_timeout", "非交互式连接空闲等待超时时间 (秒)"),
                Map.entry("interactive_timeout", "交互式连接空闲等待超时时间 (秒)"),
                Map.entry("connect_timeout", "MySQL 建立通信连接超时时间 (秒)"),
                Map.entry("innodb_buffer_pool_size", "InnoDB 缓冲池内存字节大小"),
                Map.entry("character_set_server", "数据库服务端默认字符集"),
                Map.entry("slow_query_log", "慢查询日志记录开启状态"),
                Map.entry("long_query_time", "慢查询判定耗时阈值 (秒)"),
                Map.entry("binlog_format", "二进制日志记录模式"),
                Map.entry("transaction_isolation", "默认事务隔离级别")
        );
        return descMap.getOrDefault(name.toLowerCase(), "系统全局参数");
    }

    // ==========================================
    // 5. 连接测试与基础 Schema 探测
    // ==========================================

    public DbInstanceTestResultDTO testConnection(Long id) {
        DbInstance instance = dbInstanceMapper.selectById(id);
        if (instance == null) {
            return DbInstanceTestResultDTO.builder().success(false).message("实例不存在: #" + id).errorMessage("实例不存在").build();
        }
        String password = resolvePassword(instance);
        return doTestConnection(instance.getDbType(), instance.getJdbcUrl(), instance.getUsername(), password);
    }

    public DbInstanceTestResultDTO testConnectionWithParams(DbInstanceTestRequestDTO request) {
        String safeType = JdbcUrlSecurityValidator.validateDbType(request.getDbType());
        String url;
        if (request.getJdbcUrl() == null || request.getJdbcUrl().trim().isEmpty()) {
            url = JdbcUrlSecurityValidator.buildSafeJdbcUrl(safeType, request.getHost(), request.getPort(), request.getDatabaseName());
        } else {
            url = JdbcUrlSecurityValidator.sanitizeJdbcUrl(safeType, request.getJdbcUrl());
        }
        String password = request.getPassword();
        if (password != null && !password.isEmpty() && dbCredentialCrypto.isEncryptedFormat(password)) {
            password = dbCredentialCrypto.decrypt(password);
        }
        return doTestConnection(safeType, url, request.getUsername(), password);
    }

    private boolean shouldRouteViaNoSql(String dbType, String jdbcUrl) {
        if (!NoSqlReadOnlyQueryService.isCustomQueryEngine(dbType)) {
            return false;
        }
        if ("clickhouse".equals(dbType)
                && jdbcUrl != null
                && jdbcUrl.trim().toLowerCase(Locale.ROOT).startsWith("jdbc:")
                && targetDataSourceManager != null
                && targetDataSourceManager.hasHotExternalDriver("clickhouse")) {
            return false;
        }
        return true;
    }

    private DbInstanceTestResultDTO doTestConnection(String dbType, String jdbcUrl, String username, String password) {
        long startTime = System.currentTimeMillis();
        String safeType = JdbcUrlSecurityValidator.validateDbType(dbType);
        String safeUrl = JdbcUrlSecurityValidator.sanitizeJdbcUrl(safeType, jdbcUrl);
        if (shouldRouteViaNoSql(safeType, safeUrl) && noSqlReadOnlyQueryService != null) {
            DbInstanceTestResultDTO res = noSqlReadOnlyQueryService.testConnection(safeType, safeUrl, username, password);
            if (res != null && res.getDriverSource() == null) {
                res.setDriverSource(DynamicJdbcDriverManager.SOURCE_BUILTIN);
            }
            return res;
        }

        try (TargetDataSourceManager.DirectTestConnection handle =
                     targetDataSourceManager.openDirectTestConnection(safeType, safeUrl, username, password != null ? password : "", 5)) {
            DatabaseMetaData metaData = handle.getConnection().getMetaData();
            DynamicJdbcDriverManager.ResolvedDriver resolved = handle.getResolvedDriver();
            long cost = System.currentTimeMillis() - startTime;
            String sourceLabel = DynamicJdbcDriverManager.SOURCE_EXTERNAL_HOT.equals(resolved.source())
                    ? "热加载外置驱动 v" + resolved.version()
                    : "内置驱动 v" + resolved.version();
            return DbInstanceTestResultDTO.builder()
                    .success(true)
                    .latencyMs(cost)
                    .databaseProductName(metaData.getDatabaseProductName())
                    .databaseProductVersion(metaData.getDatabaseProductVersion())
                    .driverName(metaData.getDriverName())
                    .driverVersion(resolved.version())
                    .driverSource(resolved.source())
                    .driverClassName(resolved.className())
                    .driverJarFileName(resolved.jarFileName())
                    .message("数据库连接正常！响应耗时: " + cost + "ms（" + sourceLabel + "）")
                    .build();
        } catch (BusinessException be) {
            long cost = System.currentTimeMillis() - startTime;
            log.warn("Driver unavailable or invalid for [{}]: {}", safeType, be.getMessage());
            return DbInstanceTestResultDTO.builder()
                    .success(false)
                    .latencyMs(cost)
                    .driverSource(DynamicJdbcDriverManager.SOURCE_NONE)
                    .driverClassName(targetDataSourceManager != null
                            ? targetDataSourceManager.resolveActiveDriverClassName(safeType)
                            : TargetDataSourceManager.resolveDriverClassName(safeType, safeUrl))
                    .errorMessage(be.getMessage())
                    .message(be.getMessage())
                    .build();
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - startTime;
            log.warn("Database connection test failed for [{}]: {}", safeUrl, e.getMessage());
            return DbInstanceTestResultDTO.builder()
                    .success(false)
                    .latencyMs(cost)
                    .driverClassName(targetDataSourceManager != null
                            ? targetDataSourceManager.resolveActiveDriverClassName(safeType)
                            : TargetDataSourceManager.resolveDriverClassName(safeType, safeUrl))
                    .errorMessage("数据库连接失败，请核对主机、端口、账号密码与网络可达性")
                    .message("连接失败，请核对连接参数与网络策略")
                    .build();
        }
    }

    public String buildStandardJdbcUrl(String dbType, String host, Integer port, String dbName) {
        if (host == null || host.trim().isEmpty()) return "";
        return JdbcUrlSecurityValidator.buildSafeJdbcUrl(dbType, host, port, dbName);
    }

    public int getDefaultPort(String dbType) {
        return JdbcUrlSecurityValidator.getDefaultPort(dbType);
    }

    public List<String> listDatabases(Long instanceId) {
        List<String> cached = dbListCache.get(instanceId);
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }

        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        List<String> databases = new ArrayList<>();
        String password = resolvePassword(instance);
        String defaultDb = extractDbNameFromUrl(instance.getJdbcUrl());
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());

        if (shouldRouteViaNoSql(dbType, instance.getJdbcUrl())) {
            if ("clickhouse".equals(dbType) && noSqlReadOnlyQueryService != null) {
                try {
                    SqlQueryResult res = noSqlReadOnlyQueryService.executeReadOnly(instance, defaultDb, "SHOW DATABASES", password, 5, 200);
                    if (res != null && res.getRows() != null) {
                        for (Map<String, Object> row : res.getRows()) {
                            Object firstVal = row.values().stream().findFirst().orElse(null);
                            String name = firstVal != null ? String.valueOf(firstVal) : null;
                            if (name != null && !isSystemDatabase(name) && !databases.contains(name)) {
                                databases.add(name);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.warn("探测 ClickHouse 实例 {} 数据库列表失败: {}", instance.getName(), e.getMessage());
                }
            }
        } else {
            try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), password);
                 Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(5);
                if ("postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
                    try (ResultSet rs = stmt.executeQuery("SELECT datname FROM pg_database WHERE datistemplate = false AND datname NOT IN ('postgres') ORDER BY datname")) {
                        while (rs.next()) {
                            String name = rs.getString(1);
                            if (!isSystemDatabase(name)) databases.add(name);
                        }
                    }
                } else if ("dameng".equals(dbType) || "oracle".equals(dbType)) {
                    try (ResultSet rs = stmt.executeQuery("SELECT DISTINCT OWNER FROM ALL_TABLES ORDER BY OWNER")) {
                        while (rs.next()) {
                            String owner = rs.getString(1);
                            if (!isSystemOwner(owner)) databases.add(owner);
                        }
                    }
                } else if ("sqlserver".equals(dbType)) {
                    try (ResultSet rs = stmt.executeQuery("SELECT name FROM sys.databases WHERE database_id > 4 ORDER BY name")) {
                        while (rs.next()) {
                            String name = rs.getString(1);
                            if (!isSystemDatabase(name)) databases.add(name);
                        }
                    }
                } else {
                    try (ResultSet rs = stmt.executeQuery("SHOW DATABASES")) {
                        while (rs.next()) {
                            String dbName = rs.getString(1);
                            if (!isSystemDatabase(dbName)) databases.add(dbName);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("探测实例 {} 下的数据库列表失败: {}", instance.getName(), e.getMessage());
            }
        }

        if (databases.isEmpty()) {
            if (defaultDb != null && !defaultDb.isEmpty()) databases.add(defaultDb);
            else if (instance.getDatabaseName() != null && !instance.getDatabaseName().isEmpty()) databases.add(instance.getDatabaseName());
        }
        if (defaultDb != null && !defaultDb.isEmpty() && databases.contains(defaultDb)) {
            databases.remove(defaultDb);
            databases.add(0, defaultDb);
        }

        dbListCache.put(instanceId, databases, 60_000L);
        return databases;
    }

    public List<Map<String, Object>> listTables(Long instanceId, String dbName) {
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        String rawDb = (dbName != null && !dbName.trim().isEmpty()) ? dbName.trim() : extractDbNameFromUrl(instance.getJdbcUrl());
        String targetDb = JdbcUrlSecurityValidator.validateDbName(rawDb);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String url = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), targetDb);
        String password = resolvePassword(instance);

        List<Map<String, Object>> tables = new ArrayList<>();
        if (shouldRouteViaNoSql(dbType, instance.getJdbcUrl())) {
            if (noSqlReadOnlyQueryService != null) {
                try {
                    if ("clickhouse".equals(dbType)) {
                        SqlQueryResult res = noSqlReadOnlyQueryService.executeReadOnly(instance, targetDb, "SHOW TABLES", password, DEFAULT_QUERY_TIMEOUT_SEC, 500);
                        if (res != null && res.getRows() != null) {
                            for (Map<String, Object> row : res.getRows()) {
                                Object val = row.values().stream().findFirst().orElse(null);
                                if (val != null) {
                                    Map<String, Object> map = new HashMap<>();
                                    map.put("tableName", String.valueOf(val));
                                    map.put("tableComment", "");
                                    map.put("tableRows", 0);
                                    map.put("dataLength", 0);
                                    tables.add(map);
                                }
                            }
                        }
                    } else if ("mongodb".equals(dbType)) {
                        SqlQueryResult res = noSqlReadOnlyQueryService.executeReadOnly(instance, targetDb, "{\"operation\":\"listCollections\"}", password, DEFAULT_QUERY_TIMEOUT_SEC, 500);
                        if (res != null && res.getRows() != null) {
                            for (Map<String, Object> row : res.getRows()) {
                                Object val = row.get("collection");
                                if (val != null) {
                                    Map<String, Object> map = new HashMap<>();
                                    map.put("tableName", String.valueOf(val));
                                    map.put("tableComment", "MongoDB Collection");
                                    map.put("tableRows", 0);
                                    map.put("dataLength", 0);
                                    tables.add(map);
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    log.warn("探测实例 {} 数据库 {} 表/集合列表失败: {}", instance.getName(), targetDb, e.getMessage());
                    throw metadataUnavailable(instance.getName(), "表列表", e);
                }
            }
            return tables;
        }

        try (Connection conn = targetDataSourceManager.getConnection(instance, url, instance.getUsername(), password)) {
            if ("mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) {
                String sql = "SELECT TABLE_NAME, TABLE_COMMENT, TABLE_ROWS, DATA_LENGTH, CREATE_TIME " +
                        "FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME";
                try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                    pstmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
                    pstmt.setString(1, targetDb);
                    try (ResultSet rs = pstmt.executeQuery()) {
                        while (rs.next()) {
                            Map<String, Object> map = new HashMap<>();
                            map.put("tableName", rs.getString("TABLE_NAME"));
                            map.put("tableComment", rs.getString("TABLE_COMMENT") != null ? rs.getString("TABLE_COMMENT") : "");
                            map.put("tableRows", rs.getObject("TABLE_ROWS") != null ? rs.getLong("TABLE_ROWS") : 0);
                            map.put("dataLength", rs.getObject("DATA_LENGTH") != null ? rs.getLong("DATA_LENGTH") : 0);
                            tables.add(map);
                        }
                    }
                }
            } else if ("postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
                try (Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
                    try (ResultSet rs = stmt.executeQuery("SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename")) {
                        while (rs.next()) {
                            Map<String, Object> map = new HashMap<>();
                            map.put("tableName", rs.getString(1));
                            map.put("tableComment", "");
                            map.put("tableRows", 0);
                            map.put("dataLength", 0);
                            tables.add(map);
                        }
                    }
                }
            } else if ("oracle".equals(dbType) || "dameng".equals(dbType)) {
                String schemaOwner = !targetDb.isEmpty() ? targetDb.toUpperCase(Locale.ROOT) : null;
                try (ResultSet rs = conn.getMetaData().getTables(null, schemaOwner, "%", new String[]{"TABLE"})) {
                    while (rs.next()) {
                        Map<String, Object> map = new HashMap<>();
                        map.put("tableName", rs.getString("TABLE_NAME"));
                        map.put("tableComment", rs.getString("REMARKS") != null ? rs.getString("REMARKS") : "");
                        map.put("tableRows", 0);
                        map.put("dataLength", 0);
                        tables.add(map);
                    }
                }
            } else if ("sqlserver".equals(dbType)) {
                try (Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
                    try (ResultSet rs = stmt.executeQuery("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME")) {
                        while (rs.next()) {
                            Map<String, Object> map = new HashMap<>();
                            map.put("tableName", rs.getString(1));
                            map.put("tableComment", "");
                            map.put("tableRows", 0);
                            map.put("dataLength", 0);
                            tables.add(map);
                        }
                    }
                }
            } else {
                try (ResultSet rs = conn.getMetaData().getTables(targetDb, null, "%", new String[]{"TABLE"})) {
                    while (rs.next()) {
                        Map<String, Object> map = new HashMap<>();
                        map.put("tableName", rs.getString("TABLE_NAME"));
                        map.put("tableComment", rs.getString("REMARKS") != null ? rs.getString("REMARKS") : "");
                        map.put("tableRows", 0);
                        map.put("dataLength", 0);
                        tables.add(map);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("探测实例 {} 数据库 {} 表列表连接失败 (采用兜底): {}", instance.getName(), targetDb, e.getMessage());
            throw metadataUnavailable(instance.getName(), "表列表", e);
        }

        return tables;
    }

    public List<Map<String, Object>> getTableColumns(Long instanceId, String dbName, String tableName) {
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0400", "实例不存在");

        String rawDb = (dbName != null && !dbName.trim().isEmpty()) ? dbName.trim() : extractDbNameFromUrl(instance.getJdbcUrl());
        String targetDb = JdbcUrlSecurityValidator.validateDbName(rawDb);
        String safeTable = JdbcUrlSecurityValidator.validateDbName(tableName);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String url = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), targetDb);
        String password = resolvePassword(instance);

        List<Map<String, Object>> columns = new ArrayList<>();
        if (shouldRouteViaNoSql(dbType, instance.getJdbcUrl())) {
            if ("clickhouse".equals(dbType) && noSqlReadOnlyQueryService != null) {
                try {
                    SqlQueryResult res = noSqlReadOnlyQueryService.executeReadOnly(instance, targetDb, "DESCRIBE TABLE " + safeTable, password, DEFAULT_QUERY_TIMEOUT_SEC, 500);
                    if (res != null && res.getRows() != null) {
                        for (Map<String, Object> row : res.getRows()) {
                            columns.add(createColMap(
                                    String.valueOf(row.getOrDefault("name", "")),
                                    String.valueOf(row.getOrDefault("type", "")),
                                    "YES",
                                    "",
                                    row.get("default_expression") != null ? String.valueOf(row.get("default_expression")) : null,
                                    row.get("comment") != null ? String.valueOf(row.get("comment")) : ""
                            ));
                        }
                    }
                } catch (Exception e) {
                    log.warn("查询 ClickHouse 表 {} 字段结构失败: {}", safeTable, e.getMessage());
                    throw metadataUnavailable(safeTable, "表结构", e);
                }
            }
            return columns;
        }

        try (Connection conn = targetDataSourceManager.getConnection(instance, url, instance.getUsername(), password)) {
            if ("mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) {
                String sql = "SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_KEY, COLUMN_DEFAULT, COLUMN_COMMENT " +
                        "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION";
                try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                    pstmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
                    pstmt.setString(1, targetDb);
                    pstmt.setString(2, safeTable);
                    try (ResultSet rs = pstmt.executeQuery()) {
                        while (rs.next()) {
                            Map<String, Object> map = new HashMap<>();
                            map.put("columnName", rs.getString("COLUMN_NAME"));
                            map.put("columnType", rs.getString("COLUMN_TYPE"));
                            map.put("isNullable", rs.getString("IS_NULLABLE"));
                            map.put("columnKey", rs.getString("COLUMN_KEY"));
                            map.put("columnDefault", rs.getString("COLUMN_DEFAULT"));
                            map.put("columnComment", rs.getString("COLUMN_COMMENT"));
                            columns.add(map);
                        }
                    }
                }
            } else if ("oracle".equals(dbType) || "dameng".equals(dbType)) {
                String schemaOwner = !targetDb.isEmpty() ? targetDb.toUpperCase(Locale.ROOT) : null;
                readJdbcMetaColumns(conn, null, schemaOwner, safeTable.toUpperCase(Locale.ROOT), columns);
                if (columns.isEmpty()) {
                    readJdbcMetaColumns(conn, null, !targetDb.isEmpty() ? targetDb : null, safeTable, columns);
                }
            } else if ("postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
                readJdbcMetaColumns(conn, null, "public", safeTable, columns);
                if (columns.isEmpty()) {
                    readJdbcMetaColumns(conn, null, null, safeTable, columns);
                }
            } else {
                readJdbcMetaColumns(conn, !targetDb.isEmpty() ? targetDb : null, null, safeTable, columns);
            }
        } catch (Exception e) {
            log.warn("查询表 {} 字段结构失败 (采用兜底): {}", safeTable, e.getMessage());
            throw metadataUnavailable(safeTable, "表结构", e);
        }

        return columns;
    }

    /**
     * 安全获取指定表的建表 DDL（严格校验库名与表名标识符，供托管桌面客户端与 Web 端统一复用）
     */
    public String getTableDdl(Long instanceId, String dbName, String tableName) {
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0404", "实例不存在");

        String rawDb = (dbName != null && !dbName.trim().isEmpty()) ? dbName.trim() : extractDbNameFromUrl(instance.getJdbcUrl());
        String targetDb = JdbcUrlSecurityValidator.validateDbName(rawDb);
        String safeTable = JdbcUrlSecurityValidator.validateDbName(tableName);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String url = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), targetDb);
        String password = resolvePassword(instance);

        try (Connection conn = targetDataSourceManager.getConnection(instance, url, instance.getUsername(), password)) {
            if ("mysql".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType) || "mariadb".equals(dbType)) {
                try (Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(DEFAULT_QUERY_TIMEOUT_SEC);
                    try (ResultSet rs = stmt.executeQuery("SHOW CREATE TABLE `" + targetDb + "`.`" + safeTable + "`")) {
                        if (rs.next()) {
                            String ddl = rs.getString(2);
                            if (ddl != null && !ddl.isBlank()) {
                                return ddl.endsWith(";") ? ddl : ddl + ";";
                            }
                        }
                    }
                }
            } else if ("sqlite".equals(dbType)) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT sql FROM sqlite_master WHERE type='table' AND name=?")) {
                    ps.setString(1, safeTable);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next() && rs.getString(1) != null) {
                            String ddl = rs.getString(1);
                            return ddl.endsWith(";") ? ddl : ddl + ";";
                        }
                    }
                }
            }
            // 通用兜底：基于字段元数据生成标准 CREATE TABLE 视图
            List<Map<String, Object>> cols = getTableColumns(instanceId, targetDb, safeTable);
            StringBuilder sb = new StringBuilder();
            sb.append("-- Generated DDL preview for ").append(targetDb).append(".").append(safeTable).append("\n");
            sb.append("CREATE TABLE ").append(safeTable).append(" (\n");
            for (int i = 0; i < cols.size(); i++) {
                Map<String, Object> c = cols.get(i);
                sb.append("  ").append(c.get("columnName")).append(" ").append(c.get("columnType"));
                if ("NO".equalsIgnoreCase(String.valueOf(c.get("isNullable")))) {
                    sb.append(" NOT NULL");
                }
                if (c.get("columnDefault") != null) {
                    sb.append(" DEFAULT ").append(c.get("columnDefault"));
                }
                sb.append(i + 1 < cols.size() ? ",\n" : "\n");
            }
            sb.append(");");
            return sb.toString();
        } catch (Exception e) {
            log.warn("查询表 {} 建表 DDL 失败: {}", safeTable, e.getMessage());
            throw metadataUnavailable(safeTable, "建表 DDL", e);
        }
    }

    private void readJdbcMetaColumns(Connection conn, String catalog, String schemaPattern, String tableNamePattern, List<Map<String, Object>> out) throws SQLException {
        try (ResultSet rs = conn.getMetaData().getColumns(catalog, schemaPattern, tableNamePattern, "%")) {
            while (rs.next()) {
                Map<String, Object> map = new HashMap<>();
                map.put("columnName", rs.getString("COLUMN_NAME"));
                map.put("columnType", rs.getString("TYPE_NAME"));
                map.put("isNullable", rs.getString("IS_NULLABLE"));
                map.put("columnKey", "");
                map.put("columnDefault", rs.getString("COLUMN_DEF"));
                map.put("columnComment", rs.getString("REMARKS"));
                out.add(map);
            }
        }
    }

    private Map<String, Object> createColMap(String name, String type, String isNullable, String key, String def, String comment) {
        Map<String, Object> map = new HashMap<>();
        map.put("columnName", name);
        map.put("columnType", type);
        map.put("isNullable", isNullable);
        map.put("columnKey", key != null ? key : "");
        map.put("columnDefault", def);
        map.put("columnComment", comment != null ? comment : "");
        return map;
    }

    private boolean isSystemDatabase(String name) {
        if (name == null || name.trim().isEmpty()) return true;
        String lower = name.trim().toLowerCase();
        return SYSTEM_DATABASES.contains(lower) || lower.startsWith("__") || lower.startsWith("sys_") || lower.equals("tempdb");
    }

    private boolean isSystemOwner(String owner) {
        if (owner == null) return true;
        String upper = owner.toUpperCase();
        return upper.startsWith("SYS") || upper.equals("SYSTEM") || upper.equals("CTXSYS")
                || upper.equals("MDSYS") || upper.equals("OUTLN") || upper.equals("DBSNMP");
    }

    private String extractDbNameFromUrl(String jdbcUrl) {
        if (jdbcUrl == null) return "";
        try {
            int qIdx = jdbcUrl.indexOf('?');
            String clean = qIdx > 0 ? jdbcUrl.substring(0, qIdx) : jdbcUrl;
            int slashIdx = clean.lastIndexOf('/');
            if (slashIdx > 0 && slashIdx < clean.length() - 1) {
                return clean.substring(slashIdx + 1);
            }
        } catch (Exception ignored) {}
        return "";
    }

    public String resolvePassword(DbInstance instance) {
        String cipher = instance != null ? instance.getPasswordCipher() : null;
        if (cipher == null || cipher.isEmpty()) {
            return "";
        }
        return dbCredentialCrypto.decrypt(cipher);
    }

    public String getDriverClassName(String dbType) {
        return targetDataSourceManager != null
                ? targetDataSourceManager.resolveActiveDriverClassName(dbType)
                : TargetDataSourceManager.resolveDriverClassName(dbType);
    }
}
