package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DbAccountRotationPolicyMapper;
import com.wmdb.mapper.DbEphemeralCredentialLeaseMapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.model.DbAccountRotationPolicy;
import com.wmdb.model.DbEphemeralCredentialLease;
import com.wmdb.model.DbInstance;
import com.wmdb.model.KmsExternalProviderConfig;
import com.wmdb.model.SysUser;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.ExternalKmsProviderService;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.OutboundUrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 纳管数据库账号密码自动轮换与动态临时子账号租约管理服务（P4）
 * <p>
 * 1. 支持多数据库方言（MySQL/TiDB/OceanBase、PostgreSQL/openGauss/Kingbase、Oracle/DM8、SQL Server）密码轮换；
 * 2. 轮换时强制执行「修改目标库密码 → 使用新密码直连验活 → 加密回写实例凭据 → 驱逐旧连接池」四步原子保障，
 *    验活失败绝不覆盖既有实例凭据；
 * 3. 支持动态临时最小权限子账号（优先 Vault Database Secrets Engine，否则直连目标库签发 {@code pacer_tmp_<8hex>}），
 *    到期或手动吊销时自动清理账号与 Vault 租约。
 * </p>
 */
@Slf4j
@Service
public class DbAccountRotationService {

    public static final String LEASE_SOURCE_DIRECT_DB = "DIRECT_DB";
    public static final String LEASE_SOURCE_VAULT = "VAULT_DB_ENGINE";
    public static final String LEASE_STATUS_ACTIVE = "ACTIVE";
    public static final String LEASE_STATUS_REVOKED = "REVOKED";
    public static final String LEASE_STATUS_EXPIRED = "EXPIRED";

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-zA-Z0-9_.-]{1,64}$");
    private static final Pattern SAFE_DB_NAME = Pattern.compile("^[a-zA-Z0-9_$-]{1,64}$");
    private static final Pattern SAFE_HOST = Pattern.compile("^[a-zA-Z0-9_.%:-]{1,128}$");
    private static final Pattern SAFE_VAULT_ROLE = Pattern.compile("^[a-zA-Z0-9_.-]{1,128}$");

    private static final String UPPER_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String LOWER_CHARS = "abcdefghijkmnopqrstuvwxyz";
    private static final String DIGIT_CHARS = "23456789";
    private static final String SPECIAL_CHARS = "!@#$%^&*_-+=";
    private static final String ALL_PWD_CHARS = UPPER_CHARS + LOWER_CHARS + DIGIT_CHARS + SPECIAL_CHARS;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final ObjectMapper SHARED_MAPPER = new ObjectMapper();
    private static final DateTimeFormatter UTC_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final DbAccountRotationPolicyMapper policyMapper;
    private final DbEphemeralCredentialLeaseMapper leaseMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final TargetDataSourceManager targetDataSourceManager;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final ExternalKmsProviderService externalKmsProviderService;
    private final OutboundUrlValidator outboundUrlValidator;
    private final ObjectMapper objectMapper;
    private final AuditChainService auditChainService;

    @Autowired
    public DbAccountRotationService(DbAccountRotationPolicyMapper policyMapper,
                                    DbEphemeralCredentialLeaseMapper leaseMapper,
                                    DbInstanceMapper dbInstanceMapper,
                                    TargetDataSourceManager targetDataSourceManager,
                                    DbCredentialCrypto dbCredentialCrypto,
                                    @Autowired(required = false) ExternalKmsProviderService externalKmsProviderService,
                                    @Autowired(required = false) OutboundUrlValidator outboundUrlValidator,
                                    @Autowired(required = false) ObjectMapper objectMapper,
                                    @Lazy @Autowired(required = false) AuditChainService auditChainService) {
        this.policyMapper = policyMapper;
        this.leaseMapper = leaseMapper;
        this.dbInstanceMapper = dbInstanceMapper;
        this.targetDataSourceManager = targetDataSourceManager;
        this.dbCredentialCrypto = dbCredentialCrypto;
        this.externalKmsProviderService = externalKmsProviderService;
        this.outboundUrlValidator = outboundUrlValidator;
        this.objectMapper = objectMapper != null ? objectMapper : SHARED_MAPPER;
        this.auditChainService = auditChainService;
    }

    // =========================================================================
    // 1. 纯静态多方言 SQL 生成器与严格标识符/引号转义（可离线单元测试）
    // =========================================================================

    /**
     * 生成不同数据库方言修改账号密码的 DDL 语句，严格校验标识符并转义密码字面量。
     */
    public static String buildAlterPasswordSql(String dbType, String username, String host, String newPassword) {
        String dialect = normalizeDialect(dbType);
        String safeUser = validateSafeIdentifier(username, "目标数据库用户名");
        String safeHost = validateSafeHost(host);

        return switch (dialect) {
            case "mysql", "mariadb", "tidb", "oceanbase" -> {
                String escapedPwd = escapeSingleQuotedPassword(newPassword);
                String escapedHost = safeHost.replace("'", "''");
                yield "ALTER USER '" + safeUser + "'@'" + escapedHost + "' IDENTIFIED BY '" + escapedPwd + "'";
            }
            case "postgresql", "postgres", "opengauss", "kingbase" -> {
                String escapedPwd = escapeSingleQuotedPassword(newPassword);
                yield "ALTER ROLE \"" + safeUser + "\" WITH PASSWORD '" + escapedPwd + "'";
            }
            case "oracle", "dameng", "dm", "dm8" -> {
                String escapedPwd = escapeOracleDoubleQuotedPassword(newPassword);
                yield "ALTER USER \"" + safeUser + "\" IDENTIFIED BY \"" + escapedPwd + "\"";
            }
            case "sqlserver", "mssql" -> {
                String escapedPwd = escapeSingleQuotedPassword(newPassword);
                yield "ALTER LOGIN [" + safeUser + "] WITH PASSWORD = '" + escapedPwd + "'";
            }
            default -> throw new BusinessException("A0400", "暂不支持对 [" + dbType + "] 数据库自动修改账号密码");
        };
    }

    /**
     * 生成创建最小权限临时子账号（仅限目标库 SELECT/DML）的逐条 SQL 语句列表（兼容 allowMultiQueries=false）。
     */
    public static List<String> buildCreateEphemeralUserSql(String dbType,
                                                           String ephemeralUser,
                                                           String password,
                                                           String dbName) {
        String dialect = normalizeDialect(dbType);
        String safeUser = validateSafeIdentifier(ephemeralUser, "临时子账号名称");
        String safeDb = (dbName != null && !dbName.isBlank()) ? validateSafeDbName(dbName) : "";
        List<String> stmts = new ArrayList<>();

        switch (dialect) {
            case "mysql", "mariadb", "tidb", "oceanbase" -> {
                String escapedPwd = escapeSingleQuotedPassword(password);
                stmts.add("CREATE USER '" + safeUser + "'@'%' IDENTIFIED BY '" + escapedPwd + "'");
                if (!safeDb.isEmpty()) {
                    stmts.add("GRANT SELECT, INSERT, UPDATE, DELETE ON `" + safeDb + "`.* TO '" + safeUser + "'@'%'");
                } else {
                    stmts.add("GRANT SELECT ON *.* TO '" + safeUser + "'@'%'");
                }
            }
            case "postgresql", "postgres", "opengauss", "kingbase" -> {
                String escapedPwd = escapeSingleQuotedPassword(password);
                stmts.add("CREATE ROLE \"" + safeUser + "\" LOGIN PASSWORD '" + escapedPwd + "'");
                if (!safeDb.isEmpty()) {
                    stmts.add("GRANT CONNECT ON DATABASE \"" + safeDb + "\" TO \"" + safeUser + "\"");
                }
                stmts.add("GRANT USAGE ON SCHEMA public TO \"" + safeUser + "\"");
                stmts.add("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO \"" + safeUser + "\"");
            }
            case "oracle", "dameng", "dm", "dm8" -> {
                String escapedPwd = escapeOracleDoubleQuotedPassword(password);
                stmts.add("CREATE USER \"" + safeUser + "\" IDENTIFIED BY \"" + escapedPwd + "\"");
                stmts.add("GRANT CREATE SESSION TO \"" + safeUser + "\"");
            }
            case "sqlserver", "mssql" -> {
                String escapedPwd = escapeSingleQuotedPassword(password);
                stmts.add("CREATE LOGIN [" + safeUser + "] WITH PASSWORD = '" + escapedPwd + "'");
                stmts.add("CREATE USER [" + safeUser + "] FOR LOGIN [" + safeUser + "]");
                stmts.add("ALTER ROLE [db_datareader] ADD MEMBER [" + safeUser + "]");
                stmts.add("ALTER ROLE [db_datawriter] ADD MEMBER [" + safeUser + "]");
            }
            default -> throw new BusinessException("A0400", "暂不支持对 [" + dbType + "] 数据库签发直连临时子账号");
        }
        return stmts;
    }

    /**
     * 生成彻底吊销/删除临时子账号的逐条 SQL 语句列表。
     */
    public static List<String> buildDropEphemeralUserSql(String dbType, String ephemeralUser) {
        String dialect = normalizeDialect(dbType);
        String safeUser = validateSafeIdentifier(ephemeralUser, "临时子账号名称");

        return switch (dialect) {
            case "mysql", "mariadb", "tidb", "oceanbase" ->
                    List.of("DROP USER IF EXISTS '" + safeUser + "'@'%'");
            case "postgresql", "postgres", "opengauss", "kingbase" ->
                    List.of("DROP OWNED BY \"" + safeUser + "\"", "DROP ROLE IF EXISTS \"" + safeUser + "\"");
            case "oracle", "dameng", "dm", "dm8" ->
                    List.of("DROP USER \"" + safeUser + "\" CASCADE");
            case "sqlserver", "mssql" ->
                    List.of("DROP USER IF EXISTS [" + safeUser + "]", "DROP LOGIN [" + safeUser + "]");
            default -> throw new BusinessException("A0400", "暂不支持对 [" + dbType + "] 数据库清理临时子账号");
        };
    }

    /**
     * 生成跨数据库方言安全的 24 位强随机密码（含大小写字母、数字与安全特殊字符，不含引号/反斜杠/分号）。
     */
    public static String generateStrongPassword(int length) {
        int len = Math.max(16, Math.min(length, 64));
        List<Character> chars = new ArrayList<>(len);
        chars.add(UPPER_CHARS.charAt(SECURE_RANDOM.nextInt(UPPER_CHARS.length())));
        chars.add(LOWER_CHARS.charAt(SECURE_RANDOM.nextInt(LOWER_CHARS.length())));
        chars.add(DIGIT_CHARS.charAt(SECURE_RANDOM.nextInt(DIGIT_CHARS.length())));
        chars.add(SPECIAL_CHARS.charAt(SECURE_RANDOM.nextInt(SPECIAL_CHARS.length())));
        for (int i = chars.size(); i < len; i++) {
            chars.add(ALL_PWD_CHARS.charAt(SECURE_RANDOM.nextInt(ALL_PWD_CHARS.length())));
        }
        Collections.shuffle(chars, SECURE_RANDOM);
        StringBuilder sb = new StringBuilder(len);
        for (char c : chars) {
            sb.append(c);
        }
        return sb.toString();
    }

    public static String generateEphemeralUsername() {
        byte[] bytes = new byte[4];
        SECURE_RANDOM.nextBytes(bytes);
        return "pacer_tmp_" + HexFormat.of().formatHex(bytes);
    }

    public static String validateSafeIdentifier(String ident, String label) {
        if (ident == null || ident.isBlank()) {
            throw new BusinessException("A0400", label + "不能为空");
        }
        String trimmed = ident.trim();
        if (!SAFE_IDENTIFIER.matcher(trimmed).matches()) {
            throw new BusinessException("A0400", label + "格式非法（仅允许字母、数字、下划线、点或连字符，长度 1~64）");
        }
        return trimmed;
    }

    public static String validateSafeDbName(String dbName) {
        if (dbName == null || dbName.isBlank()) {
            return "";
        }
        String trimmed = dbName.trim();
        if (!SAFE_DB_NAME.matcher(trimmed).matches()) {
            throw new BusinessException("A0400", "目标数据库名称格式非法：" + trimmed);
        }
        return trimmed;
    }

    public static String validateSafeHost(String host) {
        String h = (host == null || host.isBlank()) ? "%" : host.trim();
        if (!SAFE_HOST.matcher(h).matches()) {
            throw new BusinessException("A0400", "目标主机白名单格式非法：" + h);
        }
        return h;
    }

    public static String escapeSingleQuotedPassword(String pwd) {
        if (pwd == null || pwd.isEmpty()) {
            throw new BusinessException("A0400", "数据库账号密码不能为空");
        }
        if (pwd.indexOf('\0') >= 0 || pwd.indexOf('\r') >= 0 || pwd.indexOf('\n') >= 0 || pwd.indexOf('\\') >= 0) {
            throw new BusinessException("A0400", "数据库账号密码禁止包含反斜杠或控制字符");
        }
        return pwd.replace("'", "''");
    }

    public static String escapeOracleDoubleQuotedPassword(String pwd) {
        if (pwd == null || pwd.isEmpty()) {
            throw new BusinessException("A0400", "数据库账号密码不能为空");
        }
        if (pwd.indexOf('\0') >= 0 || pwd.indexOf('\r') >= 0 || pwd.indexOf('\n') >= 0
                || pwd.indexOf('\\') >= 0 || pwd.indexOf('"') >= 0) {
            throw new BusinessException("A0400", "Oracle/达梦账号密码禁止包含双引号、反斜杠或控制字符");
        }
        return pwd;
    }

    // =========================================================================
    // 2. 自动轮换策略 CRUD 与立即/定时密码轮换
    // =========================================================================

    public List<DbAccountRotationPolicy> listPolicies() {
        List<DbAccountRotationPolicy> policies = policyMapper.selectList(
                new QueryWrapper<DbAccountRotationPolicy>().orderByDesc("id"));
        if (policies == null || policies.isEmpty()) {
            return Collections.emptyList();
        }
        Map<Long, DbInstance> instMap = loadInstanceMap();
        for (DbAccountRotationPolicy p : policies) {
            DbInstance inst = p.getInstanceId() != null ? instMap.get(p.getInstanceId()) : null;
            if (inst != null) {
                p.setInstanceName(inst.getName());
                p.setDbType(inst.getDbType());
            }
        }
        return policies;
    }

    public DbAccountRotationPolicy savePolicy(SysUser operator, Map<String, Object> req) {
        if (req == null) {
            throw new BusinessException("A0400", "轮换策略配置不能为空");
        }
        Long id = parseLong(req.get("id"));
        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须选择目标数据库实例 (instanceId)");
        }
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) {
            throw new BusinessException("A0404", "目标数据库实例不存在: " + instanceId);
        }

        String rawUser = asTrimmedString(req.get("targetUsername"));
        String targetUsername = validateSafeIdentifier(
                (rawUser != null && !rawUser.isEmpty()) ? rawUser : instance.getUsername(),
                "目标数据库用户名");
        String targetHost = validateSafeHost(asTrimmedString(req.get("targetHost")));
        int intervalDays = clampInt(parseInt(req.get("rotationIntervalDays"), 30), 1, 365);
        String vaultRole = asTrimmedString(req.get("vaultSecretsRole"));
        if (vaultRole != null && !vaultRole.isEmpty() && !SAFE_VAULT_ROLE.matcher(vaultRole).matches()) {
            throw new BusinessException("A0400", "Vault 角色名称格式非法");
        }
        boolean enabled = parseBoolean(req.get("enabled"), false);

        String tenantId = resolveTenantId();
        String opUser = operatorName(operator);
        Date now = new Date();

        DbAccountRotationPolicy existing = null;
        if (id != null) {
            existing = policyMapper.selectById(id);
        }
        if (existing == null) {
            existing = policyMapper.selectOne(new QueryWrapper<DbAccountRotationPolicy>()
                    .eq("tenant_id", tenantId)
                    .eq("instance_id", instanceId)
                    .eq("target_username", targetUsername)
                    .eq("target_host", targetHost)
                    .last("LIMIT 1"));
        }

        boolean isNew = (existing == null);
        DbAccountRotationPolicy target = isNew ? DbAccountRotationPolicy.builder().tenantId(tenantId).build() : existing;
        target.setInstanceId(instanceId);
        target.setTargetUsername(targetUsername);
        target.setTargetHost(targetHost);
        target.setRotationIntervalDays(intervalDays);
        target.setVaultSecretsRole(vaultRole != null && !vaultRole.isEmpty() ? vaultRole : null);
        target.setEnabled(enabled);
        target.setUpdatedBy(opUser);
        target.setUpdatedAt(now);
        if (enabled && target.getNextRotationAt() == null) {
            target.setNextRotationAt(addDays(now, intervalDays));
        }

        if (isNew) {
            target.setLastStatus("PENDING");
            policyMapper.insert(target);
        } else {
            policyMapper.updateById(target);
        }
        target.setInstanceName(instance.getName());
        target.setDbType(instance.getDbType());

        recordAuditSafe(opUser, "DB_ROT_POLICY_SAVE",
                String.format("policyId=%s, instance=%s, user=%s@%s, intervalDays=%d, enabled=%s",
                        target.getId(), instance.getName(), targetUsername, targetHost, intervalDays, enabled));
        return target;
    }

    public void deletePolicy(Long policyId, SysUser operator) {
        if (policyId == null) {
            throw new BusinessException("A0400", "策略 ID 不能为空");
        }
        DbAccountRotationPolicy existing = policyMapper.selectById(policyId);
        if (existing == null) {
            throw new BusinessException("A0404", "未找到对应的密码轮换策略: " + policyId);
        }
        policyMapper.deleteById(policyId);
        recordAuditSafe(operatorName(operator), "DB_ROT_POLICY_DEL",
                String.format("policyId=%d, instanceId=%d, user=%s",
                        policyId, existing.getInstanceId(), existing.getTargetUsername()));
    }

    /**
     * 立即轮换指定策略对应的目标库账号密码：
     * 1. 生成 24 位强随机新密码；
     * 2. 通过目标库管理连接执行方言 ALTER USER/ROLE/LOGIN；
     * 3. 使用新密码建立直连测试连接验活（验活通过前绝不覆写 db_instance.passwordCipher）；
     * 4. 加密回写实例密文并立即驱逐旧连接池，写入防篡改审计链。
     */
    public Map<String, Object> rotateAccountNow(Long policyId, SysUser operator) {
        if (policyId == null) {
            throw new BusinessException("A0400", "轮换策略 ID 不能为空");
        }
        DbAccountRotationPolicy policy = policyMapper.selectById(policyId);
        if (policy == null) {
            throw new BusinessException("A0404", "未找到密码轮换策略: " + policyId);
        }
        DbInstance instance = dbInstanceMapper.selectById(policy.getInstanceId());
        if (instance == null) {
            throw new BusinessException("A0404", "策略关联的数据库实例不存在: " + policy.getInstanceId());
        }

        String opUser = operatorName(operator);
        String dbType = instance.getDbType() != null ? instance.getDbType() : "mysql";
        String jdbcUrl = resolveJdbcUrl(instance);
        String currentAdminPwd = decryptInstancePassword(instance);
        String newPassword = generateStrongPassword(24);
        String alterSql = buildAlterPasswordSql(dbType, policy.getTargetUsername(), policy.getTargetHost(), newPassword);

        try {
            // 步骤 1：在目标数据库执行改密语句
            try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), currentAdminPwd);
                 Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(15);
                stmt.execute(alterSql);
            }

            // 步骤 2：在覆写本地加密凭据前，强制使用新密码直连验活
            try (TargetDataSourceManager.DirectTestConnection verifyConn =
                         targetDataSourceManager.openDirectTestConnection(dbType, jdbcUrl, policy.getTargetUsername(), newPassword, 10)) {
                if (verifyConn == null || verifyConn.getConnection() == null || !verifyConn.getConnection().isValid(5)) {
                    throw new IllegalStateException("新密码连接探活校验未通过");
                }
            }

            // 步骤 3：验活成功后，若轮换账号即实例托管主账号，则加密更新 db_instance.passwordCipher 并驱逐旧池
            boolean syncedInstanceCred = false;
            if (instance.getUsername() != null
                    && instance.getUsername().trim().equalsIgnoreCase(policy.getTargetUsername().trim())) {
                instance.setPasswordCipher(dbCredentialCrypto.encrypt(newPassword));
                dbInstanceMapper.updateById(instance);
                targetDataSourceManager.evictInstance(instance.getId());
                syncedInstanceCred = true;
            }

            // 步骤 4：更新轮换策略时间线与状态
            Date now = new Date();
            int intervalDays = (policy.getRotationIntervalDays() != null && policy.getRotationIntervalDays() >= 1)
                    ? policy.getRotationIntervalDays() : 30;
            Date nextAt = addDays(now, intervalDays);

            policy.setLastRotatedAt(now);
            policy.setNextRotationAt(nextAt);
            policy.setLastStatus("SUCCESS");
            policy.setLastError(null);
            policy.setUpdatedBy(opUser);
            policy.setUpdatedAt(now);
            policyMapper.updateById(policy);

            recordAuditSafe(opUser, "DB_PWD_ROTATED",
                    String.format("policyId=%d, instance=%s(%d), account=%s@%s, syncedInstance=%s",
                            policy.getId(), instance.getName(), instance.getId(),
                            policy.getTargetUsername(), policy.getTargetHost(), syncedInstanceCred));

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("policyId", policy.getId());
            result.put("instanceId", instance.getId());
            result.put("instanceName", instance.getName());
            result.put("targetUsername", policy.getTargetUsername());
            result.put("status", "SUCCESS");
            result.put("instanceCredentialSynced", syncedInstanceCred);
            result.put("rotatedAt", UTC_ISO.format(now.toInstant()));
            result.put("nextRotationAt", UTC_ISO.format(nextAt.toInstant()));
            result.put("message", "目标库账号密码已安全轮换并通过新凭据连接验活");
            return result;
        } catch (Exception ex) {
            String errMsg = truncate(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName(), 500);
            policy.setLastStatus("FAILED");
            policy.setLastError(errMsg);
            policy.setUpdatedBy(opUser);
            policy.setUpdatedAt(new Date());
            policyMapper.updateById(policy);
            log.warn("[DB-Rotation] Failed rotating account {}@{} on instance {}: {}",
                    policy.getTargetUsername(), policy.getTargetHost(), instance.getId(), errMsg);
            if (ex instanceof BusinessException be) {
                throw be;
            }
            throw new BusinessException("A0500", "数据库账号密码轮换失败（原实例凭据保持不变）：" + errMsg);
        }
    }

    /**
     * 每小时自动扫描到期策略并执行纳管账号密码轮换。
     */
    @Scheduled(fixedDelay = 3600_000L)
    public void runScheduledRotations() {
        List<DbAccountRotationPolicy> duePolicies;
        try {
            duePolicies = policyMapper.selectDuePoliciesIgnoreTenant(new Date());
        } catch (Exception e) {
            log.debug("[DB-Rotation] Scheduled rotation scan skipped: {}", e.getMessage());
            return;
        }
        if (duePolicies == null || duePolicies.isEmpty()) {
            return;
        }
        for (DbAccountRotationPolicy policy : duePolicies) {
            if (policy == null || policy.getId() == null) continue;
            String tenantId = (policy.getTenantId() != null && !policy.getTenantId().isBlank())
                    ? policy.getTenantId().trim() : "1";
            TenantContextHolder.setTenantId(tenantId);
            try {
                rotateAccountNow(policy.getId(), null);
            } catch (Exception ex) {
                log.warn("[DB-Rotation] Scheduled rotation failed for policyId={}: {}", policy.getId(), ex.getMessage());
            } finally {
                TenantContextHolder.clear();
            }
        }
    }

    // =========================================================================
    // 3. 动态临时最小权限子账号签发、吊销与过期自动回收
    // =========================================================================

    public List<DbEphemeralCredentialLease> listLeases(int limit) {
        int safeLimit = clampInt(limit, 1, 200);
        List<DbEphemeralCredentialLease> leases = leaseMapper.selectList(
                new QueryWrapper<DbEphemeralCredentialLease>().orderByDesc("id").last("LIMIT " + safeLimit));
        if (leases == null || leases.isEmpty()) {
            return Collections.emptyList();
        }
        Map<Long, DbInstance> instMap = loadInstanceMap();
        for (DbEphemeralCredentialLease l : leases) {
            DbInstance inst = l.getInstanceId() != null ? instMap.get(l.getInstanceId()) : null;
            if (inst != null) {
                l.setInstanceName(inst.getName());
            }
        }
        return leases;
    }

    /**
     * 签发动态临时最小权限数据库子账号：
     * - 若指定了 vaultRole 且租户已配置 Vault 地址与访问令牌，则向 Vault Database Secrets Engine 动态申领租约；
     * - 否则直连目标数据库创建 {@code pacer_tmp_<8hex>} 最小权限子账号（限定 dbName SELECT/DML）。
     * 一次性密码仅在本次授权响应返回，绝不落库或写入日志。
     */
    public Map<String, Object> issueEphemeralLease(Long ticketId,
                                                   Long instanceId,
                                                   String dbName,
                                                   Integer ttlMinutes,
                                                   String vaultRole,
                                                   SysUser operator) {
        if (instanceId == null) {
            throw new BusinessException("A0400", "签发临时子账号必须指定数据库实例 (instanceId)");
        }
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) {
            throw new BusinessException("A0404", "目标数据库实例不存在: " + instanceId);
        }

        int safeTtlMinutes = clampInt(ttlMinutes != null ? ttlMinutes : 30, 5, 480);
        String effectiveDb = (dbName != null && !dbName.isBlank())
                ? validateSafeDbName(dbName)
                : validateSafeDbName(instance.getDatabaseName());
        String opUser = operatorName(operator);
        String tenantId = resolveTenantId();
        Date now = new Date();
        Date expiresAt = new Date(now.getTime() + safeTtlMinutes * 60_000L);

        String ephemeralUsername;
        String oneTimePassword;
        String leaseSource;
        String vaultLeaseId = null;

        String cleanVaultRole = asTrimmedString(vaultRole);
        KmsExternalProviderConfig kmsCfg = externalKmsProviderService != null ? externalKmsProviderService.getConfig() : null;
        boolean useVault = cleanVaultRole != null && !cleanVaultRole.isEmpty()
                && kmsCfg != null
                && kmsCfg.getEndpointUrl() != null && !kmsCfg.getEndpointUrl().isBlank()
                && externalKmsProviderService.decryptAuthToken(kmsCfg) != null;

        if (useVault) {
            if (!SAFE_VAULT_ROLE.matcher(cleanVaultRole).matches()) {
                throw new BusinessException("A0400", "Vault 动态凭据角色名称格式非法");
            }
            VaultDbCreds creds = requestVaultDatabaseCreds(kmsCfg, cleanVaultRole);
            ephemeralUsername = creds.username();
            oneTimePassword = creds.password();
            vaultLeaseId = creds.leaseId();
            leaseSource = LEASE_SOURCE_VAULT;
            if (creds.leaseDurationSec() > 0) {
                expiresAt = new Date(now.getTime() + creds.leaseDurationSec() * 1000L);
            }
        } else {
            ephemeralUsername = generateEphemeralUsername();
            oneTimePassword = generateStrongPassword(24);
            leaseSource = LEASE_SOURCE_DIRECT_DB;

            String dbType = instance.getDbType() != null ? instance.getDbType() : "mysql";
            String jdbcUrl = resolveJdbcUrl(instance);
            String adminPwd = decryptInstancePassword(instance);
            List<String> createSqls = buildCreateEphemeralUserSql(dbType, ephemeralUsername, oneTimePassword, effectiveDb);

            try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), adminPwd);
                 Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(15);
                for (String sql : createSqls) {
                    stmt.execute(sql);
                }
            } catch (Exception ex) {
                throw new BusinessException("A0500", "创建目标库临时子账号失败：" + truncate(ex.getMessage(), 300));
            }
        }

        DbEphemeralCredentialLease lease = DbEphemeralCredentialLease.builder()
                .tenantId(tenantId)
                .ticketId(ticketId)
                .instanceId(instanceId)
                .dbName(effectiveDb.isEmpty() ? null : effectiveDb)
                .ephemeralUsername(ephemeralUsername)
                .leaseSource(leaseSource)
                .vaultLeaseId(vaultLeaseId)
                .status(LEASE_STATUS_ACTIVE)
                .issuedBy(opUser)
                .expiresAt(expiresAt)
                .createdAt(now)
                .build();
        leaseMapper.insert(lease);

        recordAuditSafe(opUser, "DB_EPHEM_ISSUED",
                String.format("leaseId=%s, instance=%s(%d), db=%s, user=%s, source=%s, ttlMin=%d",
                        lease.getId(), instance.getName(), instanceId, effectiveDb, ephemeralUsername, leaseSource, safeTtlMinutes));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("leaseId", lease.getId());
        resp.put("instanceId", instanceId);
        resp.put("instanceName", instance.getName());
        resp.put("dbName", lease.getDbName());
        resp.put("ticketId", ticketId);
        resp.put("ephemeralUsername", ephemeralUsername);
        resp.put("oneTimePassword", oneTimePassword);
        resp.put("leaseSource", leaseSource);
        resp.put("vaultLeaseId", vaultLeaseId);
        resp.put("expiresAt", UTC_ISO.format(expiresAt.toInstant()));
        resp.put("status", LEASE_STATUS_ACTIVE);
        return resp;
    }

    public Map<String, Object> revokeEphemeralLease(Long leaseId, SysUser operator) {
        if (leaseId == null) {
            throw new BusinessException("A0400", "临时凭据租约 ID 不能为空");
        }
        DbEphemeralCredentialLease lease = leaseMapper.selectById(leaseId);
        if (lease == null) {
            throw new BusinessException("A0404", "未找到对应的临时子账号租约: " + leaseId);
        }
        return revokeLeaseInternal(lease, LEASE_STATUS_REVOKED, operatorName(operator));
    }

    /**
     * 每 5 分钟自动回收已过期的临时数据库子账号或 Vault 动态租约。
     */
    @Scheduled(fixedDelay = 300_000L)
    public void cleanupExpiredLeases() {
        List<DbEphemeralCredentialLease> expired;
        try {
            expired = leaseMapper.selectExpiredActiveLeasesIgnoreTenant(new Date());
        } catch (Exception e) {
            log.debug("[DB-Rotation] Expired lease cleanup skipped: {}", e.getMessage());
            return;
        }
        if (expired == null || expired.isEmpty()) {
            return;
        }
        for (DbEphemeralCredentialLease lease : expired) {
            if (lease == null || lease.getId() == null) continue;
            String tenantId = (lease.getTenantId() != null && !lease.getTenantId().isBlank())
                    ? lease.getTenantId().trim() : "1";
            TenantContextHolder.setTenantId(tenantId);
            try {
                revokeLeaseInternal(lease, LEASE_STATUS_EXPIRED, "scheduler");
            } catch (Exception ex) {
                log.warn("[DB-Rotation] Cleanup expired lease id={} failed: {}", lease.getId(), ex.getMessage());
            } finally {
                TenantContextHolder.clear();
            }
        }
    }

    private Map<String, Object> revokeLeaseInternal(DbEphemeralCredentialLease lease,
                                                    String finalStatus,
                                                    String operator) {
        if (!LEASE_STATUS_ACTIVE.equalsIgnoreCase(lease.getStatus())) {
            Map<String, Object> already = new LinkedHashMap<>();
            already.put("leaseId", lease.getId());
            already.put("ephemeralUsername", lease.getEphemeralUsername());
            already.put("status", lease.getStatus());
            already.put("message", "该临时子账号租约已处于失效状态");
            return already;
        }

        if (LEASE_SOURCE_VAULT.equalsIgnoreCase(lease.getLeaseSource())
                && lease.getVaultLeaseId() != null && !lease.getVaultLeaseId().isBlank()) {
            revokeVaultLease(lease.getVaultLeaseId());
        } else {
            DbInstance instance = dbInstanceMapper.selectById(lease.getInstanceId());
            if (instance != null) {
                String dbType = instance.getDbType() != null ? instance.getDbType() : "mysql";
                String jdbcUrl = resolveJdbcUrl(instance);
                String adminPwd = decryptInstancePassword(instance);
                List<String> dropSqls = buildDropEphemeralUserSql(dbType, lease.getEphemeralUsername());
                try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), adminPwd);
                     Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(15);
                    for (int i = 0; i < dropSqls.size(); i++) {
                        try {
                            stmt.execute(dropSqls.get(i));
                        } catch (Exception stepEx) {
                            // 若前置清理步骤（如 PG DROP OWNED）因角色已不存在报错，继续执行最终 DROP
                            if (i == dropSqls.size() - 1) {
                                throw stepEx;
                            }
                            log.debug("[DB-Rotation] Non-fatal pre-drop step for {}: {}", lease.getEphemeralUsername(), stepEx.getMessage());
                        }
                    }
                } catch (Exception ex) {
                    throw new BusinessException("A0500", "吊销目标库临时子账号失败：" + truncate(ex.getMessage(), 300));
                }
            }
        }

        Date now = new Date();
        lease.setStatus(finalStatus);
        lease.setRevokedAt(now);
        leaseMapper.updateById(lease);

        recordAuditSafe(operator, "DB_EPHEM_REVOKED",
                String.format("leaseId=%d, instanceId=%d, user=%s, source=%s, status=%s",
                        lease.getId(), lease.getInstanceId(), lease.getEphemeralUsername(),
                        lease.getLeaseSource(), finalStatus));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("leaseId", lease.getId());
        resp.put("ephemeralUsername", lease.getEphemeralUsername());
        resp.put("status", finalStatus);
        resp.put("revokedAt", UTC_ISO.format(now.toInstant()));
        resp.put("message", "临时子账号租约已彻底吊销并清理");
        return resp;
    }

    // =========================================================================
    // 4. Vault Database Secrets Engine 调用（严格 SSRF 校验）
    // =========================================================================

    private record VaultDbCreds(String username, String password, String leaseId, long leaseDurationSec) {}

    private VaultDbCreds requestVaultDatabaseCreds(KmsExternalProviderConfig kmsCfg, String roleName) {
        String endpoint = stripTrailingSlash(kmsCfg.getEndpointUrl().trim());
        String token = externalKmsProviderService.decryptAuthToken(kmsCfg);
        String url = endpoint + "/v1/database/creds/" + roleName;
        if (outboundUrlValidator != null) {
            outboundUrlValidator.validateOrThrow(url);
        }

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("X-Vault-Token", token);
            conn.setRequestProperty("User-Agent", "Pacer-DB-Lease/1.0");

            int code = conn.getResponseCode();
            String body = readStreamBounded(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream(), 65536);
            if (code < 200 || code >= 300) {
                throw new BusinessException("A0500", "Vault 动态凭据签发失败 (HTTP " + code + ")：" + truncate(body, 200));
            }
            JsonNode root = objectMapper.readTree(body);
            String user = root.path("data").path("username").asText("");
            String pwd = root.path("data").path("password").asText("");
            String leaseId = root.path("lease_id").asText("");
            long duration = root.path("lease_duration").asLong(1800L);
            if (user.isBlank() || pwd.isBlank()) {
                throw new BusinessException("A0500", "Vault 动态凭据响应缺少 username/password 字段");
            }
            return new VaultDbCreds(user, pwd, leaseId, duration);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0500", "调用 Vault 动态凭据引擎异常：" + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void revokeVaultLease(String vaultLeaseId) {
        if (externalKmsProviderService == null) return;
        KmsExternalProviderConfig kmsCfg = externalKmsProviderService.getConfig();
        if (kmsCfg == null || kmsCfg.getEndpointUrl() == null || kmsCfg.getEndpointUrl().isBlank()) return;
        String token = externalKmsProviderService.decryptAuthToken(kmsCfg);
        if (token == null || token.isBlank()) return;

        String url = stripTrailingSlash(kmsCfg.getEndpointUrl().trim()) + "/v1/sys/leases/revoke";
        if (outboundUrlValidator != null) {
            outboundUrlValidator.validateOrThrow(url);
        }

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);
            conn.setRequestMethod("PUT");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("X-Vault-Token", token);

            byte[] payload = objectMapper.writeValueAsString(Map.of("lease_id", vaultLeaseId))
                    .getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new BusinessException("A0500", "Vault 租约吊销返回异常状态码: HTTP " + code);
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0500", "调用 Vault 吊销租约失败：" + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // =========================================================================
    // 内部工具方法
    // =========================================================================

    private String resolveJdbcUrl(DbInstance instance) {
        if (instance.getJdbcUrl() != null && !instance.getJdbcUrl().isBlank()) {
            return instance.getJdbcUrl().trim();
        }
        return JdbcUrlSecurityValidator.buildSafeJdbcUrl(
                instance.getDbType(), instance.getHost(), instance.getPort(), instance.getDatabaseName());
    }

    private String decryptInstancePassword(DbInstance instance) {
        if (instance == null || instance.getPasswordCipher() == null || instance.getPasswordCipher().isBlank()) {
            return "";
        }
        return dbCredentialCrypto.decrypt(instance.getPasswordCipher());
    }

    private Map<Long, DbInstance> loadInstanceMap() {
        Map<Long, DbInstance> map = new HashMap<>();
        try {
            List<DbInstance> all = dbInstanceMapper.selectList(new QueryWrapper<>());
            if (all != null) {
                for (DbInstance inst : all) {
                    if (inst != null && inst.getId() != null) {
                        map.put(inst.getId(), inst);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private static String normalizeDialect(String dbType) {
        return (dbType == null || dbType.isBlank()) ? "mysql" : dbType.trim().toLowerCase(Locale.ROOT);
    }

    private static String readStreamBounded(InputStream is, int maxBytes) throws Exception {
        if (is == null) return "";
        try (InputStream in = is; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[2048];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                int toWrite = Math.min(n, maxBytes - total);
                if (toWrite > 0) {
                    out.write(buf, 0, toWrite);
                    total += toWrite;
                }
                if (total >= maxBytes) break;
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static String stripTrailingSlash(String s) {
        String out = s;
        while (out.endsWith("/")) out = out.substring(0, out.length() - 1);
        return out;
    }

    private static Date addDays(Date base, int days) {
        return new Date(base.getTime() + days * 24L * 3600L * 1000L);
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    private static String asTrimmedString(Object v) {
        return v == null ? null : String.valueOf(v).trim();
    }

    private static Long parseLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new BusinessException("A0400", "数值参数格式非法: " + s);
        }
    }

    private static int parseInt(Object v, int fallback) {
        if (v == null) return fallback;
        if (v instanceof Number n) return n.intValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return fallback;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean parseBoolean(Object v, boolean fallback) {
        if (v == null) return fallback;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(v).trim();
        if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
        if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
        return fallback;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static String operatorName(SysUser user) {
        return (user != null && user.getUsername() != null && !user.getUsername().isBlank())
                ? user.getUsername().trim() : "scheduler";
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [DB-ROTATION] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append DB rotation audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }
}
