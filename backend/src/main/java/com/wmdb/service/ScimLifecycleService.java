package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.security.JwtBlacklistService;
import lombok.extern.slf4j.Slf4j;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SCIM 2.0 (RFC 7643/7644) 身份目录同步与入转调离（Joiner/Mover/Leaver）自动化处置服务（P3）
 */
@Slf4j
@Service
public class ScimLifecycleService {

    public static final String SCIM_USER_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:User";
    public static final String SCIM_ENTERPRISE_USER_SCHEMA = "urn:ietf:params:scim:schemas:extension:enterprise:2.0:User";
    public static final String SCIM_LIST_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:ListResponse";
    public static final String SCIM_SP_CONFIG_SCHEMA = "urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig";
    public static final String SCIM_ERROR_SCHEMA = "urn:ietf:params:scim:api:messages:2.0:Error";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Pattern SCIM_EQ_FILTER = Pattern.compile(
            "^\\s*([a-zA-Z0-9_.:-]+)\\s+eq\\s+(?:\"([^\"]*)\"|'([^']*)'|(\\S+))\\s*$",
            Pattern.CASE_INSENSITIVE
    );

    private final ScimProvisioningConfigMapper configMapper;
    private final ScimLifecycleEventMapper eventMapper;
    private final SysUserMapper sysUserMapper;
    private final QueryAccessRequestMapper queryAccessRequestMapper;
    private final OpenApiKeyMapper openApiKeyMapper;
    private final SqlTicketMapper sqlTicketMapper;
    private final JwtBlacklistService jwtBlacklistService;
    private final PasswordEncoder passwordEncoder;
    private final TaskService taskService;
    private final TicketApprovalStageMapper ticketApprovalStageMapper;
    private final JdbcTemplate jdbcTemplate;
    private final AuditChainService auditChainService;

    @Value("${wmdb.scim.bearer-token:}")
    private String envBearerToken = "";

    @Autowired
    public ScimLifecycleService(ScimProvisioningConfigMapper configMapper,
                                ScimLifecycleEventMapper eventMapper,
                                SysUserMapper sysUserMapper,
                                QueryAccessRequestMapper queryAccessRequestMapper,
                                OpenApiKeyMapper openApiKeyMapper,
                                SqlTicketMapper sqlTicketMapper,
                                JwtBlacklistService jwtBlacklistService,
                                PasswordEncoder passwordEncoder,
                                @Autowired(required = false) TaskService taskService,
                                @Autowired(required = false) TicketApprovalStageMapper ticketApprovalStageMapper,
                                @Autowired(required = false) JdbcTemplate jdbcTemplate,
                                @Autowired(required = false) AuditChainService auditChainService) {
        this.configMapper = configMapper;
        this.eventMapper = eventMapper;
        this.sysUserMapper = sysUserMapper;
        this.queryAccessRequestMapper = queryAccessRequestMapper;
        this.openApiKeyMapper = openApiKeyMapper;
        this.sqlTicketMapper = sqlTicketMapper;
        this.jwtBlacklistService = jwtBlacklistService;
        this.passwordEncoder = passwordEncoder;
        this.taskService = taskService;
        this.ticketApprovalStageMapper = ticketApprovalStageMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.auditChainService = auditChainService;
    }

    public void setEnvBearerToken(String envBearerToken) {
        this.envBearerToken = envBearerToken != null ? envBearerToken : "";
    }

    // =========================================================================
    // 1. 管理端配置与 SCIM Bearer Token 轮换
    // =========================================================================

    public ScimProvisioningConfig getConfig() {
        String tenantId = resolveTenantId();
        ScimProvisioningConfig existing = configMapper.selectOne(
                new QueryWrapper<ScimProvisioningConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        if (existing != null) {
            return normalizeConfig(existing, tenantId);
        }
        return defaultConfig(tenantId);
    }

    public ScimProvisioningConfig updateConfig(SysUser admin, ScimProvisioningConfig req) {
        if (req == null) {
            throw new BusinessException("A0400", "SCIM 同步配置不能为空");
        }
        String tenantId = resolveTenantId();
        String operator = operatorName(admin);

        ScimProvisioningConfig existing = configMapper.selectOne(
                new QueryWrapper<ScimProvisioningConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        boolean isNew = (existing == null);
        ScimProvisioningConfig target = isNew ? defaultConfig(tenantId) : normalizeConfig(existing, tenantId);

        if (req.getEnabled() != null) target.setEnabled(req.getEnabled());
        if (req.getAutoFreezeMoverGrants() != null) target.setAutoFreezeMoverGrants(req.getAutoFreezeMoverGrants());
        if (req.getAutoRevokeLeaverSessions() != null) target.setAutoRevokeLeaverSessions(req.getAutoRevokeLeaverSessions());
        if (req.getAutoCancelLeaverScheduled() != null) target.setAutoCancelLeaverScheduled(req.getAutoCancelLeaverScheduled());
        if (req.getFallbackHandoffManager() != null) {
            target.setFallbackHandoffManager(trimNullable(req.getFallbackHandoffManager(), 128));
        }

        target.setTenantId(tenantId);
        target.setUpdatedBy(operator);
        target.setUpdatedAt(new Date());

        if (isNew) {
            configMapper.insert(target);
        } else {
            configMapper.updateById(target);
        }

        target.setHasToken(hasConfiguredToken(target));
        recordAuditSafe(operator, "SCIM_CONFIG_UPDATE",
                String.format("enabled=%s, autoFreezeMover=%s, autoRevokeLeaver=%s, autoCancelScheduled=%s",
                        target.getEnabled(), target.getAutoFreezeMoverGrants(),
                        target.getAutoRevokeLeaverSessions(), target.getAutoCancelLeaverScheduled()));
        return target;
    }

    /**
     * 生成并轮换加密强随机 SCIM Bearer Token：仅落库 SHA-256 哈希与脱敏前缀提示，明文令牌仅在本次响应返回一次。
     */
    public Map<String, Object> rotateBearerToken(SysUser admin) {
        String tenantId = resolveTenantId();
        String operator = operatorName(admin);

        byte[] raw = new byte[32];
        SECURE_RANDOM.nextBytes(raw);
        String plainToken = "scim_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String tokenHash = sha256Hex(plainToken);
        String hint = plainToken.substring(0, Math.min(11, plainToken.length())) + "..."
                + plainToken.substring(Math.max(0, plainToken.length() - 4));

        ScimProvisioningConfig existing = configMapper.selectOne(
                new QueryWrapper<ScimProvisioningConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        boolean isNew = (existing == null);
        ScimProvisioningConfig target = isNew ? defaultConfig(tenantId) : normalizeConfig(existing, tenantId);

        target.setBearerTokenHash(tokenHash);
        target.setBearerTokenHint(hint);
        target.setUpdatedBy(operator);
        target.setUpdatedAt(new Date());

        if (isNew) {
            configMapper.insert(target);
        } else {
            configMapper.updateById(target);
        }
        target.setHasToken(true);

        recordAuditSafe(operator, "SCIM_TOKEN_ROTATE", "SCIM Bearer Token rotated, hint=" + hint);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("bearerToken", plainToken);
        resp.put("bearerTokenHint", hint);
        resp.put("scimBasePath", "/scim/v2");
        resp.put("message", "新的 SCIM 2.0 Bearer 凭据已签发，请立即妥善保存，关闭后将不再明文显示");
        return resp;
    }

    // =========================================================================
    // 2. SCIM Bearer 恒定时间鉴权
    // =========================================================================

    public static boolean verifyBearerTokenConstantTime(String presentedToken, String storedSha256Hex) {
        if (presentedToken == null || presentedToken.isBlank()
                || storedSha256Hex == null || storedSha256Hex.isBlank()) {
            return false;
        }
        String presentedHash = sha256Hex(presentedToken.trim());
        return MessageDigest.isEqual(
                presentedHash.getBytes(StandardCharsets.UTF_8),
                storedSha256Hex.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)
        );
    }

    /**
     * 校验 SCIM 2.0 请求头中的 Authorization: Bearer &lt;token&gt;，返回命中的租户配置。
     */
    public ScimProvisioningConfig authenticateScimBearer(String authHeader) {
        String presented = extractBearerToken(authHeader);
        if (presented == null) {
            throw new BusinessException("A0220", "缺少有效的 SCIM Bearer 认证凭据");
        }

        // 1. 优先匹配 DB 中已启用的 SCIM 租户配置（支持多租户）
        List<ScimProvisioningConfig> enabledConfigs = configMapper.selectAllEnabledIgnoreTenant();
        if (enabledConfigs == null || enabledConfigs.isEmpty()) {
            ScimProvisioningConfig fallback = configMapper.selectOne(
                    new QueryWrapper<ScimProvisioningConfig>().eq("enabled", true).last("LIMIT 1"));
            if (fallback != null) {
                enabledConfigs = List.of(fallback);
            }
        }
        if (enabledConfigs != null) {
            for (ScimProvisioningConfig cfg : enabledConfigs) {
                if (cfg != null && Boolean.TRUE.equals(cfg.getEnabled())
                        && verifyBearerTokenConstantTime(presented, cfg.getBearerTokenHash())) {
                    return normalizeConfig(cfg, cfg.getTenantId() != null ? cfg.getTenantId() : "1");
                }
            }
        }

        // 2. 兼容通过环境变量 WMDB_SCIM_BEARER_TOKEN 配置的静态同步令牌（恒定时间 SHA-256 比对）
        String envTok = envBearerToken != null ? envBearerToken.trim() : "";
        if (!envTok.isEmpty() && verifyBearerTokenConstantTime(presented, sha256Hex(envTok))) {
            ScimProvisioningConfig cfg = getConfig();
            cfg.setEnabled(true);
            return cfg;
        }

        throw new BusinessException("A0220", "SCIM 2.0 鉴权失败：Bearer 凭据无效或 SCIM 身份同步尚未启用");
    }

    // =========================================================================
    // 3. SCIM 2.0 标准用户协议 (RFC 7643 / 7644)
    // =========================================================================

    public Map<String, Object> getServiceProviderConfig() {
        Map<String, Object> sp = new LinkedHashMap<>();
        sp.put("schemas", List.of(SCIM_SP_CONFIG_SCHEMA));
        sp.put("documentationUri", "/api/v1/compliance/scim/config");
        sp.put("patch", Map.of("supported", true));
        sp.put("bulk", Map.of("supported", false, "maxOperations", 0, "maxPayloadSize", 0));
        sp.put("filter", Map.of("supported", true, "maxResults", 100));
        sp.put("changePassword", Map.of("supported", false));
        sp.put("sort", Map.of("supported", false));
        sp.put("etag", Map.of("supported", false));
        sp.put("authenticationSchemes", List.of(Map.of(
                "type", "oauthbearertoken",
                "name", "OAuth Bearer Token",
                "description", "SCIM 2.0 Bearer Token authentication via Authorization header",
                "primary", true
        )));
        return sp;
    }

    public Map<String, Object> listScimUsers(String filter, Integer startIndex, Integer count) {
        int safeStart = (startIndex != null && startIndex >= 1) ? startIndex : 1;
        int safeCount = (count != null && count >= 1) ? Math.min(count, 100) : 50;

        QueryWrapper<SysUser> qw = new QueryWrapper<SysUser>().orderByAsc("id");
        applyScimFilter(qw, filter);
        List<SysUser> allMatched = sysUserMapper.selectList(qw);
        if (allMatched == null) {
            allMatched = Collections.emptyList();
        }

        int total = allMatched.size();
        int fromIdx = Math.min(safeStart - 1, total);
        int toIdx = Math.min(fromIdx + safeCount, total);
        List<Map<String, Object>> resources = new ArrayList<>();
        for (int i = fromIdx; i < toIdx; i++) {
            resources.add(toScimUserResource(allMatched.get(i)));
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("schemas", List.of(SCIM_LIST_SCHEMA));
        resp.put("totalResults", total);
        resp.put("startIndex", safeStart);
        resp.put("itemsPerPage", resources.size());
        resp.put("Resources", resources);
        return resp;
    }

    public Map<String, Object> getScimUser(String id) {
        SysUser user = findUserByScimIdOrThrow(id);
        return toScimUserResource(user);
    }

    public Map<String, Object> createScimUser(Map<String, Object> payload, String actor) {
        if (payload == null) {
            throw new BusinessException("A0400", "SCIM 用户载荷不能为空");
        }
        String username = stringVal(payload.get("userName"));
        if (username == null || username.isBlank()) {
            throw new BusinessException("A0400", "SCIM 用户缺少必填字段 userName");
        }
        username = username.trim();
        String externalId = trimNullable(stringVal(payload.get("externalId")), 128);

        SysUser dup = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("username", username).last("LIMIT 1"));
        if (dup != null) {
            throw new BusinessException("A0409", "SCIM 用户已存在: " + username);
        }

        String displayName = extractDisplayName(payload, username);
        String email = extractPrimaryMultiValue(payload.get("emails"));
        String phone = extractPrimaryMultiValue(payload.get("phoneNumbers"));
        String department = extractDepartment(payload);
        String resourceGroup = extractResourceGroup(payload);
        String jobNo = extractEmployeeNumber(payload);
        boolean active = extractBoolean(payload.get("active"), true);

        String randomPwdHash = passwordEncoder != null
                ? passwordEncoder.encode(UUID.randomUUID() + "!Scim2")
                : UUID.randomUUID().toString();

        SysUser user = SysUser.builder()
                .tenantId(resolveTenantId())
                .username(username)
                .externalId(externalId)
                .realName(displayName)
                .email(email)
                .phone(phone)
                .department(department)
                .resourceGroup(resourceGroup != null ? resourceGroup : "默认核心业务资源组")
                .jobNo(jobNo)
                .role("DEV")
                .passwordHash(randomPwdHash)
                .passwordCipher(randomPwdHash)
                .status(active ? 1 : 0)
                .authSource("SCIM")
                .emailVerified(email != null ? 1 : 0)
                .phoneVerified(phone != null ? 1 : 0)
                .build();
        sysUserMapper.insert(user);

        recordLifecycleEvent("JOINER", user, null, department, null, user.getResourceGroup(),
                List.of("通过 SCIM 2.0 创建新入职账号（默认最小权限角色 DEV，active=" + active + "）"),
                actor, "SUCCESS");

        if (!active) {
            handleLeaver(user, actor, null);
        }
        return toScimUserResource(user);
    }

    public Map<String, Object> replaceScimUser(String id, Map<String, Object> payload, String actor) {
        if (payload == null) {
            throw new BusinessException("A0400", "SCIM 用户更新载荷不能为空");
        }
        SysUser user = findUserByScimIdOrThrow(id);
        String prevDept = user.getDepartment();
        String prevGroup = user.getResourceGroup();
        boolean prevActive = !Integer.valueOf(0).equals(user.getStatus());

        String extId = trimNullable(stringVal(payload.get("externalId")), 128);
        if (extId != null) user.setExternalId(extId);
        String displayName = extractDisplayName(payload, user.getRealName());
        if (displayName != null && !displayName.isBlank()) user.setRealName(displayName);
        String email = extractPrimaryMultiValue(payload.get("emails"));
        if (email != null) user.setEmail(email);
        String phone = extractPrimaryMultiValue(payload.get("phoneNumbers"));
        if (phone != null) user.setPhone(phone);
        String jobNo = extractEmployeeNumber(payload);
        if (jobNo != null) user.setJobNo(jobNo);

        String newDept = extractDepartment(payload);
        String newGroup = extractResourceGroup(payload);
        boolean newActive = extractBoolean(payload.get("active"), prevActive);

        if (newDept != null) user.setDepartment(newDept);
        if (newGroup != null) user.setResourceGroup(newGroup);
        user.setStatus(newActive ? 1 : 0);
        sysUserMapper.updateById(user);

        if (prevActive && !newActive) {
            handleLeaver(user, actor, null);
        } else if (newActive && hasOrgChanged(prevDept, user.getDepartment(), prevGroup, user.getResourceGroup())) {
            handleMover(user, prevDept, user.getDepartment(), prevGroup, user.getResourceGroup(), actor);
        } else if (!prevActive && newActive) {
            recordLifecycleEvent("REACTIVATE", user, prevDept, user.getDepartment(), prevGroup, user.getResourceGroup(),
                    List.of("通过 SCIM 2.0 重新激活账号(status=1)"), actor, "SUCCESS");
        }
        return toScimUserResource(user);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> patchScimUser(String id, Map<String, Object> patchPayload, String actor) {
        if (patchPayload == null) {
            throw new BusinessException("A0400", "SCIM PATCH 请求体不能为空");
        }
        SysUser user = findUserByScimIdOrThrow(id);
        String prevDept = user.getDepartment();
        String prevGroup = user.getResourceGroup();
        boolean prevActive = !Integer.valueOf(0).equals(user.getStatus());

        Object opsObj = patchPayload.get("Operations");
        if (opsObj == null) {
            opsObj = patchPayload.get("operations");
        }
        if (!(opsObj instanceof List<?> ops) || ops.isEmpty()) {
            throw new BusinessException("A0400", "SCIM PATCH 请求缺少 Operations 数组");
        }

        Boolean targetActive = null;
        String targetDept = null;
        String targetGroup = null;

        for (Object item : ops) {
            if (!(item instanceof Map<?, ?> opMap)) continue;
            String op = stringVal(opMap.get("op"));
            String path = stringVal(opMap.get("path"));
            Object value = opMap.get("value");

            if ("remove".equalsIgnoreCase(op)) {
                if (path != null && path.toLowerCase(Locale.ROOT).contains("department")) {
                    targetDept = "";
                } else if (path != null && path.toLowerCase(Locale.ROOT).contains("resourcegroup")) {
                    targetGroup = "";
                }
                continue;
            }

            if (path == null || path.isBlank()) {
                if (value instanceof Map<?, ?> valMap) {
                    Map<String, Object> m = (Map<String, Object>) valMap;
                    if (m.containsKey("active")) {
                        targetActive = extractBoolean(m.get("active"), prevActive);
                    }
                    String d = extractDepartment(m);
                    if (d != null) targetDept = d;
                    String g = extractResourceGroup(m);
                    if (g != null) targetGroup = g;
                    String dn = extractDisplayName(m, null);
                    if (dn != null && !dn.isBlank()) user.setRealName(dn);
                    String em = extractPrimaryMultiValue(m.get("emails"));
                    if (em != null) user.setEmail(em);
                    String ph = extractPrimaryMultiValue(m.get("phoneNumbers"));
                    if (ph != null) user.setPhone(ph);
                }
            } else {
                String lp = path.trim().toLowerCase(Locale.ROOT);
                if ("active".equals(lp)) {
                    targetActive = extractBoolean(value, prevActive);
                } else if (lp.equals("department") || lp.endsWith(":department") || lp.endsWith(".department")) {
                    targetDept = stringVal(value);
                } else if (lp.equals("resourcegroup") || lp.equals("groups")) {
                    targetGroup = (value instanceof Collection<?>) ? extractResourceGroup(Map.of("groups", value)) : stringVal(value);
                } else if (lp.equals("displayname") || lp.equals("name.formatted")) {
                    String dn = stringVal(value);
                    if (dn != null && !dn.isBlank()) user.setRealName(dn);
                } else if (lp.startsWith("emails")) {
                    String em = (value instanceof Collection<?>) ? extractPrimaryMultiValue(value) : stringVal(value);
                    if (em != null) user.setEmail(em);
                } else if (lp.startsWith("phonenumbers")) {
                    String ph = (value instanceof Collection<?>) ? extractPrimaryMultiValue(value) : stringVal(value);
                    if (ph != null) user.setPhone(ph);
                } else if (lp.equals("externalid")) {
                    user.setExternalId(trimNullable(stringVal(value), 128));
                } else if (lp.equals(SCIM_ENTERPRISE_USER_SCHEMA.toLowerCase(Locale.ROOT)) && value instanceof Map<?, ?> ent) {
                    String d = stringVal(((Map<?, ?>) ent).get("department"));
                    if (d != null) targetDept = d;
                    String empNo = stringVal(((Map<?, ?>) ent).get("employeeNumber"));
                    if (empNo != null) user.setJobNo(empNo);
                }
            }
        }

        if (targetDept != null) user.setDepartment(targetDept);
        if (targetGroup != null) user.setResourceGroup(targetGroup);
        boolean nextActive = targetActive != null ? targetActive : prevActive;
        user.setStatus(nextActive ? 1 : 0);
        sysUserMapper.updateById(user);

        if (prevActive && !nextActive) {
            handleLeaver(user, actor, null);
        } else if (nextActive && hasOrgChanged(prevDept, user.getDepartment(), prevGroup, user.getResourceGroup())) {
            handleMover(user, prevDept, user.getDepartment(), prevGroup, user.getResourceGroup(), actor);
        } else if (!prevActive && nextActive) {
            recordLifecycleEvent("REACTIVATE", user, prevDept, user.getDepartment(), prevGroup, user.getResourceGroup(),
                    List.of("通过 SCIM 2.0 PATCH 重新激活账号(status=1)"), actor, "SUCCESS");
        }
        return toScimUserResource(user);
    }

    public void deleteScimUser(String id, String actor) {
        SysUser user = findUserByScimIdOrThrow(id);
        handleLeaver(user, actor, null);
    }

    // =========================================================================
    // 4. Mover (转岗) & Leaver (离职) 自动安全处置引擎
    // =========================================================================

    /**
     * 员工转岗 (Mover) 自动处置：冻结原临时库表查询授权并回收 DEV_LEAD/LEAD 临时审批角色，防止权限累积膨胀。
     */
    public ScimLifecycleEvent handleMover(SysUser user,
                                          String prevDept,
                                          String newDept,
                                          String prevGroup,
                                          String newGroup,
                                          String actor) {
        if (user == null || user.getUsername() == null) {
            throw new BusinessException("A0400", "目标用户无效");
        }
        ScimProvisioningConfig cfg = getConfig();
        List<String> actions = new ArrayList<>();

        if (newDept != null) user.setDepartment(newDept);
        if (newGroup != null) user.setResourceGroup(newGroup);

        if (Boolean.TRUE.equals(cfg.getAutoFreezeMoverGrants())) {
            int revokedGrants = revokeUserQueryAccessGrants(
                    user.getUsername(),
                    "部门/资源组变更（SCIM Mover），系统自动冻结并回收原临时查询授权"
            );
            actions.add("冻结并回收临时库表查询授权(" + revokedGrants + "条)");

            String updatedRoles = stripTemporaryApproverRoles(user.getRole());
            if (!Objects.equals(updatedRoles, user.getRole())) {
                String oldRole = user.getRole();
                user.setRole(updatedRoles);
                actions.add("自动回收临时审批角色(" + oldRole + " -> " + updatedRoles + ")");
            }
        } else {
            actions.add("策略未开启自动冻结转岗授权，仅同步组织架构字段");
        }

        sysUserMapper.updateById(user);
        return recordLifecycleEvent("MOVER", user, prevDept, user.getDepartment(), prevGroup, user.getResourceGroup(),
                actions, actor, "SUCCESS");
    }

    /**
     * 员工离职 (Leaver) 自动处置：
     * 1. 立即冻结账号 (status=0)；
     * 2. 吊销全端 JWT 与 SSO 会话；
     * 3. 禁用该用户名下所有 OpenAPI 密钥 (status=0)；
     * 4. 回收所有临时查询授权；
     * 5. 终止其提交的定时/待执行 SQL 工单 (status=TERMINATED)；
     * 6. 清理云端桌面连接加密备份记录；
     * 7. 将其名下待办审批任务转交给指定/兜底交接主管。
     */
    public ScimLifecycleEvent handleLeaver(SysUser user, String actor, String handoffManager) {
        if (user == null || user.getUsername() == null) {
            throw new BusinessException("A0400", "目标用户无效");
        }
        ScimProvisioningConfig cfg = getConfig();
        String effectiveHandoff = (handoffManager != null && !handoffManager.isBlank())
                ? handoffManager.trim()
                : trimNullable(cfg.getFallbackHandoffManager(), 128);

        List<String> actions = new ArrayList<>();

        // 1. 冻结账号
        user.setStatus(0);
        sysUserMapper.updateById(user);
        actions.add("冻结账号(status=0)");

        // 2. 吊销全端 JWT / SSO 会话
        if (Boolean.TRUE.equals(cfg.getAutoRevokeLeaverSessions()) && jwtBlacklistService != null) {
            jwtBlacklistService.revokeUserTokens(user);
            actions.add("吊销全端 JWT 与登录会话");
        }

        // 3. 吊销用户名下全部 OpenAPI 密钥
        int revokedApiKeys = revokeUserOpenApiKeys(user.getUsername());
        actions.add("吊销 OpenAPI 密钥(" + revokedApiKeys + "个)");

        // 4. 回收全部临时查询授权
        int revokedGrants = revokeUserQueryAccessGrants(user.getUsername(), "员工离职（SCIM Leaver）自动回收查询授权");
        actions.add("回收临时查询授权(" + revokedGrants + "条)");

        // 5. 终止该用户的待执行 / 定时排期工单
        if (Boolean.TRUE.equals(cfg.getAutoCancelLeaverScheduled())) {
            int cancelledTickets = cancelUserScheduledTickets(user);
            actions.add("终止待执行/定时工单(" + cancelledTickets + "单)");
        }

        // 6. 清理该用户云端连接凭据备份
        if (Boolean.TRUE.equals(cfg.getAutoRevokeLeaverSessions())) {
            int clearedBackups = clearUserClientBackups(user);
            if (clearedBackups >= 0) {
                actions.add("清理云端直连凭据备份(" + clearedBackups + "条)");
            }
        }

        // 7. 转交该用户名下待办审批任务给交接主管
        if (effectiveHandoff != null && !effectiveHandoff.equalsIgnoreCase(user.getUsername())) {
            int reassigned = reassignPendingApprovals(user.getUsername(), effectiveHandoff);
            actions.add("转交待办审批任务(" + reassigned + "项)->" + effectiveHandoff);
        }

        return recordLifecycleEvent("LEAVER", user, user.getDepartment(), user.getDepartment(),
                user.getResourceGroup(), user.getResourceGroup(), actions, actor, "SUCCESS");
    }

    public List<ScimLifecycleEvent> listEvents(int limit) {
        int safeLimit = Math.max(1, Math.min(limit > 0 ? limit : 50, 200));
        List<ScimLifecycleEvent> list = eventMapper.selectList(
                new QueryWrapper<ScimLifecycleEvent>().orderByDesc("id").last("LIMIT " + safeLimit));
        return list != null ? list : Collections.emptyList();
    }

    /**
     * 管理端演练接口：模拟触发指定用户的转岗 (MOVER) 或离职 (LEAVER) 自动化合规处置流程。
     */
    public ScimLifecycleEvent simulateLifecycleEvent(SysUser admin,
                                                     String eventType,
                                                     String username,
                                                     String newDept,
                                                     String newGroup,
                                                     String handoffManager) {
        if (username == null || username.isBlank()) {
            throw new BusinessException("A0400", "请指定目标用户名");
        }
        String normType = eventType != null ? eventType.trim().toUpperCase(Locale.ROOT) : "";
        if (!"MOVER".equals(normType) && !"LEAVER".equals(normType)) {
            throw new BusinessException("A0400", "仅支持模拟 MOVER（转岗）或 LEAVER（离职）生命周期事件");
        }
        SysUser target = sysUserMapper.selectOne(
                new QueryWrapper<SysUser>().eq("username", username.trim()).last("LIMIT 1"));
        if (target == null) {
            throw new BusinessException("A0404", "未找到目标用户: " + username.trim());
        }
        if (admin != null && target.getUsername().equalsIgnoreCase(admin.getUsername()) && "LEAVER".equals(normType)) {
            throw new BusinessException("A0400", "为防止误锁自身管理员会话，禁止对当前登录管理员账号执行离职模拟");
        }
        String actor = "SIMULATE:" + operatorName(admin);
        if ("MOVER".equals(normType)) {
            String prevDept = target.getDepartment();
            String prevGroup = target.getResourceGroup();
            String nextDept = (newDept != null && !newDept.isBlank()) ? newDept.trim() : prevDept;
            String nextGroup = (newGroup != null && !newGroup.isBlank()) ? newGroup.trim() : prevGroup;
            return handleMover(target, prevDept, nextDept, prevGroup, nextGroup, actor);
        }
        return handleLeaver(target, actor, handoffManager);
    }

    // =========================================================================
    // 内部处置辅助方法
    // =========================================================================

    private int revokeUserQueryAccessGrants(String username, String reason) {
        if (queryAccessRequestMapper == null || username == null || username.isBlank()) {
            return 0;
        }
        return queryAccessRequestMapper.update(null, new UpdateWrapper<QueryAccessRequest>()
                .eq("applicant_username", username.trim())
                .in("status", "APPROVED", "PENDING")
                .set("status", "REVOKED")
                .set("approve_comment", reason)
                .set("updated_at", new Date()));
    }

    private int revokeUserOpenApiKeys(String username) {
        if (openApiKeyMapper == null || username == null || username.isBlank()) {
            return 0;
        }
        return openApiKeyMapper.update(null, new UpdateWrapper<OpenApiKey>()
                .eq("principal", username.trim())
                .eq("status", 1)
                .set("status", 0)
                .set("updated_at", new Date()));
    }

    private int cancelUserScheduledTickets(SysUser user) {
        if (sqlTicketMapper == null || user == null) {
            return 0;
        }
        Set<String> ids = JwtBlacklistService.collectUserIdentifiers(user);
        if (ids.isEmpty()) {
            return 0;
        }
        return sqlTicketMapper.update(null, new UpdateWrapper<SqlTicket>()
                .in("applicant_id_card", ids)
                .in("status", "WAITING_EXECUTION", "SCHEDULED")
                .set("status", "TERMINATED"));
    }

    private int clearUserClientBackups(SysUser user) {
        if (jdbcTemplate == null || user == null) {
            return -1;
        }
        Set<String> ids = JwtBlacklistService.collectUserIdentifiers(user);
        if (ids.isEmpty()) {
            return 0;
        }
        int total = 0;
        try {
            String tenantId = resolveTenantId();
            for (String identifier : ids) {
                total += jdbcTemplate.update(
                        "DELETE FROM client_connection_backup WHERE tenant_id = ? AND user_identifier = ?",
                        tenantId, identifier);
            }
            return total;
        } catch (Exception e) {
            log.debug("Clear client_connection_backup skipped: {}", e.getMessage());
            return 0;
        }
    }

    private int reassignPendingApprovals(String leaverUsername, String handoffManager) {
        int count = 0;
        if (taskService != null) {
            try {
                List<Task> tasks = taskService.createTaskQuery().taskAssignee(leaverUsername).list();
                if (tasks != null) {
                    for (Task task : tasks) {
                        taskService.setAssignee(task.getId(), handoffManager);
                        count++;
                    }
                }
            } catch (Exception e) {
                log.debug("Workflow pending task handoff skipped: {}", e.getMessage());
            }
        }
        if (ticketApprovalStageMapper != null) {
            try {
                List<TicketApprovalStage> activeStages = ticketApprovalStageMapper.selectList(
                        new QueryWrapper<TicketApprovalStage>()
                                .eq("status", "ACTIVE")
                                .eq("approver_type", "USER")
                                .like("approver_value", leaverUsername));
                if (activeStages != null) {
                    for (TicketApprovalStage stage : activeStages) {
                        String val = stage.getApproverValue();
                        if (val == null) continue;
                        List<String> updated = new ArrayList<>();
                        boolean changed = false;
                        for (String part : val.split("[,\\s]+")) {
                            String p = part.trim();
                            if (p.isEmpty()) continue;
                            if (p.equalsIgnoreCase(leaverUsername)) {
                                if (!updated.contains(handoffManager)) updated.add(handoffManager);
                                changed = true;
                            } else if (!updated.contains(p)) {
                                updated.add(p);
                            }
                        }
                        if (changed) {
                            stage.setApproverValue(String.join(",", updated));
                            stage.setLastComment("原审批人离职，系统自动转交至 " + handoffManager);
                            ticketApprovalStageMapper.updateById(stage);
                            count++;
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("Approval stage handoff skipped: {}", e.getMessage());
            }
        }
        return count;
    }

    public static String stripTemporaryApproverRoles(String rawRole) {
        if (rawRole == null || rawRole.isBlank()) {
            return "DEV";
        }
        List<String> kept = new ArrayList<>();
        boolean removedAny = false;
        for (String tok : rawRole.split("[,\\[\\]\\s\"']+")) {
            String clean = tok.trim().toUpperCase(Locale.ROOT);
            if (clean.isEmpty()) continue;
            if ("DEV_LEAD".equals(clean) || "LEAD".equals(clean)) {
                removedAny = true;
                continue;
            }
            if (!kept.contains(clean)) {
                kept.add(clean);
            }
        }
        if (!removedAny) {
            return rawRole;
        }
        if (kept.isEmpty()) {
            kept.add("DEV");
        }
        return String.join(",", kept);
    }

    private ScimLifecycleEvent recordLifecycleEvent(String eventType,
                                                    SysUser user,
                                                    String prevDept,
                                                    String newDept,
                                                    String prevGroup,
                                                    String newGroup,
                                                    List<String> actions,
                                                    String actor,
                                                    String status) {
        String actionsText = actions != null ? String.join("; ", actions) : "";
        ScimLifecycleEvent evt = ScimLifecycleEvent.builder()
                .tenantId(resolveTenantId())
                .eventType(eventType)
                .externalId(user.getExternalId())
                .username(user.getUsername())
                .previousDepartment(prevDept)
                .newDepartment(newDept)
                .previousResourceGroup(prevGroup)
                .newResourceGroup(newGroup)
                .actionsTaken(actionsText)
                .actor(actor != null && !actor.isBlank() ? actor : "SCIM_IDP")
                .status(status)
                .createdAt(new Date())
                .build();
        eventMapper.insert(evt);
        recordAuditSafe(evt.getActor(), "SCIM_" + eventType,
                String.format("user=%s, actions=[%s]", user.getUsername(), actionsText));
        return evt;
    }

    private SysUser findUserByScimIdOrThrow(String id) {
        if (id == null || id.isBlank()) {
            throw new BusinessException("A0404", "SCIM 用户标识不能为空");
        }
        String clean = id.trim();
        SysUser user = null;
        if (clean.matches("^\\d+$")) {
            user = sysUserMapper.selectById(Long.parseLong(clean));
        }
        if (user == null) {
            user = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("external_id", clean).last("LIMIT 1"));
        }
        if (user == null) {
            user = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("username", clean).last("LIMIT 1"));
        }
        if (user == null) {
            throw new BusinessException("A0404", "未找到对应的 SCIM 用户资源: " + clean);
        }
        return user;
    }

    private void applyScimFilter(QueryWrapper<SysUser> qw, String filter) {
        if (filter == null || filter.isBlank()) return;
        Matcher m = SCIM_EQ_FILTER.matcher(filter);
        if (!m.matches()) return;
        String attr = m.group(1).toLowerCase(Locale.ROOT);
        String val = m.group(2) != null ? m.group(2) : (m.group(3) != null ? m.group(3) : m.group(4));
        if (val == null) return;
        switch (attr) {
            case "username" -> qw.eq("username", val);
            case "externalid" -> qw.eq("external_id", val);
            case "emails.value", "email" -> qw.eq("email", val);
            case "active" -> qw.eq("status", "true".equalsIgnoreCase(val) ? 1 : 0);
            default -> {
                // Unsupported filter attribute: return unfiltered safely
            }
        }
    }

    public static Map<String, Object> toScimUserResource(SysUser user) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("schemas", List.of(SCIM_USER_SCHEMA, SCIM_ENTERPRISE_USER_SCHEMA));
        res.put("id", user.getId() != null ? String.valueOf(user.getId()) : user.getUsername());
        if (user.getExternalId() != null && !user.getExternalId().isBlank()) {
            res.put("externalId", user.getExternalId());
        }
        res.put("userName", user.getUsername());
        String display = (user.getRealName() != null && !user.getRealName().isBlank())
                ? user.getRealName() : user.getUsername();
        res.put("displayName", display);
        res.put("name", Map.of("formatted", display));
        res.put("active", !Integer.valueOf(0).equals(user.getStatus()));

        if (user.getEmail() != null && !user.getEmail().isBlank()) {
            res.put("emails", List.of(Map.of("value", user.getEmail(), "type", "work", "primary", true)));
        } else {
            res.put("emails", Collections.emptyList());
        }
        if (user.getPhone() != null && !user.getPhone().isBlank()) {
            res.put("phoneNumbers", List.of(Map.of("value", user.getPhone(), "type", "work", "primary", true)));
        } else {
            res.put("phoneNumbers", Collections.emptyList());
        }
        if (user.getResourceGroup() != null && !user.getResourceGroup().isBlank()) {
            res.put("groups", List.of(Map.of("display", user.getResourceGroup())));
        } else {
            res.put("groups", Collections.emptyList());
        }

        Map<String, Object> enterprise = new LinkedHashMap<>();
        if (user.getDepartment() != null) enterprise.put("department", user.getDepartment());
        if (user.getJobNo() != null) enterprise.put("employeeNumber", user.getJobNo());
        res.put(SCIM_ENTERPRISE_USER_SCHEMA, enterprise);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("resourceType", "User");
        meta.put("location", "/scim/v2/Users/" + res.get("id"));
        res.put("meta", meta);
        return res;
    }

    private static boolean hasOrgChanged(String prevDept, String newDept, String prevGroup, String newGroup) {
        String pd = prevDept != null ? prevDept.trim() : "";
        String nd = newDept != null ? newDept.trim() : "";
        String pg = prevGroup != null ? prevGroup.trim() : "";
        String ng = newGroup != null ? newGroup.trim() : "";
        return !pd.equals(nd) || !pg.equals(ng);
    }

    private static String extractBearerToken(String authHeader) {
        if (authHeader == null || authHeader.isBlank()) return null;
        String trimmed = authHeader.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String tok = trimmed.substring(7).trim();
            return tok.isEmpty() ? null : tok;
        }
        return null;
    }

    private static String extractDisplayName(Map<String, Object> payload, String fallback) {
        String display = stringVal(payload.get("displayName"));
        if (display != null && !display.isBlank()) return display.trim();
        Object nameObj = payload.get("name");
        if (nameObj instanceof Map<?, ?> nameMap) {
            String formatted = stringVal(nameMap.get("formatted"));
            if (formatted != null && !formatted.isBlank()) return formatted.trim();
            String family = stringVal(nameMap.get("familyName"));
            String given = stringVal(nameMap.get("givenName"));
            String combined = ((family != null ? family : "") + (given != null ? given : "")).trim();
            if (!combined.isEmpty()) return combined;
        }
        return fallback;
    }

    private static String extractPrimaryMultiValue(Object raw) {
        if (raw instanceof String s && !s.isBlank()) return s.trim();
        if (raw instanceof Collection<?> col) {
            String first = null;
            for (Object item : col) {
                if (item instanceof String s && !s.isBlank()) {
                    return s.trim();
                }
                if (item instanceof Map<?, ?> map) {
                    String val = stringVal(map.get("value"));
                    if (val == null || val.isBlank()) continue;
                    if (first == null) first = val.trim();
                    if (Boolean.TRUE.equals(map.get("primary"))) {
                        return val.trim();
                    }
                }
            }
            return first;
        }
        return null;
    }

    private static String extractDepartment(Map<String, Object> payload) {
        String direct = stringVal(payload.get("department"));
        if (direct != null) return direct.trim();
        Object ext = payload.get(SCIM_ENTERPRISE_USER_SCHEMA);
        if (ext instanceof Map<?, ?> map) {
            String d = stringVal(map.get("department"));
            if (d != null) return d.trim();
        }
        return null;
    }

    private static String extractEmployeeNumber(Map<String, Object> payload) {
        String direct = stringVal(payload.get("employeeNumber"));
        if (direct != null) return direct.trim();
        Object ext = payload.get(SCIM_ENTERPRISE_USER_SCHEMA);
        if (ext instanceof Map<?, ?> map) {
            String empNo = stringVal(map.get("employeeNumber"));
            if (empNo != null) return empNo.trim();
        }
        return null;
    }

    private static String extractResourceGroup(Map<String, Object> payload) {
        String direct = stringVal(payload.get("resourceGroup"));
        if (direct != null) return direct.trim();
        Object groups = payload.get("groups");
        if (groups instanceof Collection<?> col) {
            List<String> names = new ArrayList<>();
            for (Object item : col) {
                if (item instanceof String s && !s.isBlank()) {
                    names.add(s.trim());
                } else if (item instanceof Map<?, ?> map) {
                    String disp = stringVal(map.get("display"));
                    if (disp == null || disp.isBlank()) disp = stringVal(map.get("value"));
                    if (disp != null && !disp.isBlank()) names.add(disp.trim());
                }
            }
            if (!names.isEmpty()) {
                return String.join(",", names);
            }
        }
        return null;
    }

    private static boolean extractBoolean(Object raw, boolean defaultVal) {
        if (raw == null) return defaultVal;
        if (raw instanceof Boolean b) return b;
        if (raw instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(raw).trim();
        if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
        if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
        return defaultVal;
    }

    private static String stringVal(Object raw) {
        return raw != null ? String.valueOf(raw) : null;
    }

    private static String trimNullable(String value, int maxLen) {
        if (value == null) return null;
        String t = value.trim();
        if (t.isEmpty()) return null;
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static String operatorName(SysUser admin) {
        return (admin != null && admin.getUsername() != null && !admin.getUsername().isBlank())
                ? admin.getUsername().trim() : "admin";
    }

    private boolean hasConfiguredToken(ScimProvisioningConfig cfg) {
        return (cfg != null && cfg.getBearerTokenHash() != null && !cfg.getBearerTokenHash().isBlank())
                || (envBearerToken != null && !envBearerToken.isBlank());
    }

    private ScimProvisioningConfig defaultConfig(String tenantId) {
        ScimProvisioningConfig cfg = ScimProvisioningConfig.builder()
                .tenantId(tenantId)
                .enabled(false)
                .autoFreezeMoverGrants(true)
                .autoRevokeLeaverSessions(true)
                .autoCancelLeaverScheduled(true)
                .build();
        cfg.setHasToken(hasConfiguredToken(cfg));
        return cfg;
    }

    private ScimProvisioningConfig normalizeConfig(ScimProvisioningConfig cfg, String tenantId) {
        if (cfg.getTenantId() == null || cfg.getTenantId().isBlank()) cfg.setTenantId(tenantId);
        if (cfg.getEnabled() == null) cfg.setEnabled(false);
        if (cfg.getAutoFreezeMoverGrants() == null) cfg.setAutoFreezeMoverGrants(true);
        if (cfg.getAutoRevokeLeaverSessions() == null) cfg.setAutoRevokeLeaverSessions(true);
        if (cfg.getAutoCancelLeaverScheduled() == null) cfg.setAutoCancelLeaverScheduled(true);
        cfg.setHasToken(hasConfiguredToken(cfg));
        return cfg;
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [SCIM] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append SCIM audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }
}
