package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.HrDirectorySyncConfigMapper;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.HrDirectorySyncConfig;
import com.wmdb.model.ScimLifecycleEvent;
import com.wmdb.model.SysUser;
import com.wmdb.security.DbCredentialCrypto;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.directory.*;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 企业 HR 通讯录原生事件回调（飞书 / 钉钉 / 企业微信）与定时 LDAP/AD 增量同步服务（P4）
 * <p>
 * 1. 接收飞书、钉钉、企业微信通讯录变更事件，全部采用恒定时间 ({@link MessageDigest#isEqual}) 校验签名或 Token；
 * 2. 将离职事件（{@code contact.user.deleted_v3} / {@code user_leave_org} / {@code delete_user}）与
 *    转岗/部门变更事件（{@code contact.user.updated_v3} / {@code user_modify_org} / {@code update_user}）
 *    实时桥接至 {@link ScimLifecycleService#handleLeaver} 与 {@link ScimLifecycleService#handleMover}；
 * 3. 定时增量扫描 LDAP/AD 目录（识别 AD {@code userAccountControl &amp; 0x0002} 禁用位、已删除 DN 与部门变更）并自动处置。
 * </p>
 */
@Slf4j
@Service
public class HrDirectorySyncService {

    public static final String PROVIDER_FEISHU = "feishu";
    public static final String PROVIDER_DINGTALK = "dingtalk";
    public static final String PROVIDER_WECOM = "wecom";

    public static final int AD_UAC_ACCOUNTDISABLE = 0x0002;
    private static final long MAX_TIMESTAMP_DRIFT_MS = 3600_000L;
    private static final String MASK_PLACEHOLDER = "********";
    private static final ObjectMapper SHARED_MAPPER = new ObjectMapper();
    private static final DateTimeFormatter UTC_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private static final Pattern XML_CHANGE_TYPE = Pattern.compile("<ChangeType>(?:<!\\[CDATA\\[)?([^<\\]]+)(?:\\]\\]>)?<\\/ChangeType>");
    private static final Pattern XML_USER_ID = Pattern.compile("<UserID>(?:<!\\[CDATA\\[)?([^<\\]]+)(?:\\]\\]>)?<\\/UserID>");
    private static final Pattern XML_DEPARTMENT = Pattern.compile("<Department>(?:<!\\[CDATA\\[)?([^<\\]]+)(?:\\]\\]>)?<\\/Department>");

    public record LdapDirectoryEntry(
            String dn,
            String username,
            String displayName,
            String email,
            String department,
            int userAccountControl
    ) {
        public boolean isAccountDisabled() {
            return (userAccountControl & AD_UAC_ACCOUNTDISABLE) != 0;
        }
    }

    private final HrDirectorySyncConfigMapper configMapper;
    private final SysUserMapper sysUserMapper;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final EnterpriseSsoService enterpriseSsoService;
    private final ObjectMapper objectMapper;
    private final ScimLifecycleService scimLifecycleService;
    private final AuditChainService auditChainService;

    @Autowired
    public HrDirectorySyncService(HrDirectorySyncConfigMapper configMapper,
                                  SysUserMapper sysUserMapper,
                                  DbCredentialCrypto dbCredentialCrypto,
                                  @Autowired(required = false) EnterpriseSsoService enterpriseSsoService,
                                  @Autowired(required = false) ObjectMapper objectMapper,
                                  @Lazy @Autowired(required = false) ScimLifecycleService scimLifecycleService,
                                  @Lazy @Autowired(required = false) AuditChainService auditChainService) {
        this.configMapper = configMapper;
        this.sysUserMapper = sysUserMapper;
        this.dbCredentialCrypto = dbCredentialCrypto;
        this.enterpriseSsoService = enterpriseSsoService;
        this.objectMapper = objectMapper != null ? objectMapper : SHARED_MAPPER;
        this.scimLifecycleService = scimLifecycleService;
        this.auditChainService = auditChainService;
    }

    // =========================================================================
    // 1. 纯静态恒定时间验签工具（飞书 / 钉钉 / 企业微信）
    // =========================================================================

    /**
     * 飞书事件订阅 SHA-256 签名计算：SHA256(timestamp + nonce + encryptKey + rawBody)。
     */
    public static String computeFeishuSignature(String timestamp, String nonce, String encryptKey, String rawBody) {
        String raw = nonNull(timestamp) + nonNull(nonce) + nonNull(encryptKey) + nonNull(rawBody);
        return sha256Hex(raw);
    }

    public static boolean verifyFeishuSignature(String timestamp,
                                                String nonce,
                                                String encryptKey,
                                                String rawBody,
                                                String presentedSignature) {
        if (isBlank(encryptKey) || isBlank(presentedSignature)) {
            return false;
        }
        String expected = computeFeishuSignature(timestamp, nonce, encryptKey.trim(), rawBody);
        return constantTimeEqualsIgnoreCase(expected, presentedSignature.trim());
    }

    public static boolean verifyFeishuTokenConstantTime(String presentedToken, String storedSha256Hex) {
        if (isBlank(presentedToken) || isBlank(storedSha256Hex)) {
            return false;
        }
        String presentedHash = sha256Hex(presentedToken.trim());
        return constantTimeEqualsIgnoreCase(presentedHash, storedSha256Hex.trim());
    }

    /**
     * 钉钉事件回调 HMAC-SHA256 签名计算：Base64(HMAC-SHA256(secret, timestamp + "\n" + secret))。
     */
    public static String computeDingTalkSignature(String timestamp, String secret) {
        if (isBlank(timestamp) || isBlank(secret)) {
            throw new IllegalArgumentException("DingTalk timestamp and secret must not be blank");
        }
        try {
            String stringToSign = timestamp.trim() + "\n" + secret.trim();
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.trim().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute DingTalk HMAC-SHA256 signature", e);
        }
    }

    public static boolean verifyDingTalkSignature(String timestamp, String secret, String presentedSign) {
        if (isBlank(timestamp) || isBlank(secret) || isBlank(presentedSign)) {
            return false;
        }
        if (!isTimestampWithinWindow(timestamp.trim(), MAX_TIMESTAMP_DRIFT_MS)) {
            return false;
        }
        String expected = computeDingTalkSignature(timestamp.trim(), secret.trim());
        String rawPresented = presentedSign.trim();
        if (constantTimeEqualsExact(expected, rawPresented)) {
            return true;
        }
        try {
            String decoded = URLDecoder.decode(rawPresented, StandardCharsets.UTF_8);
            return constantTimeEqualsExact(expected, decoded);
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 企业微信回调 SHA-1 签名计算：SHA1(sort(token, timestamp, nonce))。
     */
    public static String computeWeComSignature(String token, String timestamp, String nonce) {
        String[] arr = new String[]{nonNull(token).trim(), nonNull(timestamp).trim(), nonNull(nonce).trim()};
        Arrays.sort(arr);
        String joined = arr[0] + arr[1] + arr[2];
        return sha1Hex(joined);
    }

    public static boolean verifyWeComSignature(String token, String timestamp, String nonce, String presentedSignature) {
        if (isBlank(token) || isBlank(timestamp) || isBlank(nonce) || isBlank(presentedSignature)) {
            return false;
        }
        String expected = computeWeComSignature(token, timestamp, nonce);
        return constantTimeEqualsIgnoreCase(expected, presentedSignature.trim());
    }

    // =========================================================================
    // 2. 管理端配置查询与更新
    // =========================================================================

    public HrDirectorySyncConfig getConfig() {
        String tenantId = resolveTenantId();
        HrDirectorySyncConfig existing = configMapper.selectOne(
                new QueryWrapper<HrDirectorySyncConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        if (existing != null) {
            return normalizeConfig(existing, tenantId);
        }
        return defaultConfig(tenantId);
    }

    public HrDirectorySyncConfig updateConfig(SysUser admin, Map<String, Object> req) {
        if (req == null) {
            throw new BusinessException("A0400", "通讯录同步配置不能为空");
        }
        String tenantId = resolveTenantId();
        String operator = operatorName(admin);

        HrDirectorySyncConfig existing = configMapper.selectOne(
                new QueryWrapper<HrDirectorySyncConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        boolean isNew = (existing == null);
        HrDirectorySyncConfig target = isNew ? defaultConfig(tenantId) : normalizeConfig(existing, tenantId);

        if (req.containsKey("enabled") && req.get("enabled") != null) {
            target.setEnabled(parseBoolean(req.get("enabled"), false));
        }
        if (req.containsKey("ldapSyncEnabled") && req.get("ldapSyncEnabled") != null) {
            target.setLdapSyncEnabled(parseBoolean(req.get("ldapSyncEnabled"), false));
        }
        if (req.containsKey("ldapSyncIntervalMinutes") && req.get("ldapSyncIntervalMinutes") != null) {
            target.setLdapSyncIntervalMinutes(clampInt(parseInt(req.get("ldapSyncIntervalMinutes"), 30), 5, 1440));
        }
        if (req.containsKey("feishuWebhookEnabled") && req.get("feishuWebhookEnabled") != null) {
            target.setFeishuWebhookEnabled(parseBoolean(req.get("feishuWebhookEnabled"), false));
        }
        if (req.containsKey("dingtalkWebhookEnabled") && req.get("dingtalkWebhookEnabled") != null) {
            target.setDingtalkWebhookEnabled(parseBoolean(req.get("dingtalkWebhookEnabled"), false));
        }
        if (req.containsKey("wecomWebhookEnabled") && req.get("wecomWebhookEnabled") != null) {
            target.setWecomWebhookEnabled(parseBoolean(req.get("wecomWebhookEnabled"), false));
        }

        String feishuEncryptKey = asTrimmedString(req.get("feishuEncryptKey"));
        if (!isBlank(feishuEncryptKey) && !MASK_PLACEHOLDER.equals(feishuEncryptKey)) {
            target.setFeishuEncryptKeyCipher(dbCredentialCrypto.encrypt(feishuEncryptKey));
        }
        String feishuVerifyToken = asTrimmedString(req.get("feishuVerifyToken"));
        if (!isBlank(feishuVerifyToken) && !MASK_PLACEHOLDER.equals(feishuVerifyToken)) {
            target.setFeishuVerifyTokenHash(sha256Hex(feishuVerifyToken));
        }
        String dingtalkSecret = asTrimmedString(req.get("dingtalkSecret"));
        if (!isBlank(dingtalkSecret) && !MASK_PLACEHOLDER.equals(dingtalkSecret)) {
            target.setDingtalkSecretCipher(dbCredentialCrypto.encrypt(dingtalkSecret));
        }
        String wecomToken = asTrimmedString(req.get("wecomToken"));
        if (!isBlank(wecomToken) && !MASK_PLACEHOLDER.equals(wecomToken)) {
            // 优先将企微 Token 加密存储以支持标准 SHA-1 回调签名；若超长则降级为 SHA-256 哈希
            String enc = dbCredentialCrypto != null ? dbCredentialCrypto.encrypt(wecomToken) : null;
            if (enc != null && enc.length() <= 128) {
                target.setWecomTokenHash(enc);
            } else {
                target.setWecomTokenHash(sha256Hex(wecomToken));
            }
        }

        target.setTenantId(tenantId);
        target.setUpdatedBy(operator);
        target.setUpdatedAt(new Date());

        if (isNew) {
            configMapper.insert(target);
        } else {
            configMapper.updateById(target);
        }

        recordAuditSafe(operator, "HR_SYNC_CFG_UPD",
                String.format("enabled=%s, ldap=%s, feishu=%s, dingtalk=%s, wecom=%s",
                        target.getEnabled(), target.getLdapSyncEnabled(),
                        target.getFeishuWebhookEnabled(), target.getDingtalkWebhookEnabled(),
                        target.getWecomWebhookEnabled()));
        return normalizeConfig(target, tenantId);
    }

    // =========================================================================
    // 3. 原生 HR Webhook 回调处理（飞书 / 钉钉 / 企业微信）
    // =========================================================================

    /**
     * 处理企业微信 GET URL 验证握手（校验 msg_signature 后回显 echostr）。
     */
    public String verifyWeComUrlHandshake(String msgSignature, String timestamp, String nonce, String echostr) {
        if (isBlank(echostr)) {
            throw new BusinessException("A0400", "缺少企业微信 echostr 验证参数");
        }
        List<HrDirectorySyncConfig> candidates = loadEnabledConfigs();
        for (HrDirectorySyncConfig cfg : candidates) {
            if (!Boolean.TRUE.equals(cfg.getWecomWebhookEnabled())) continue;
            String plainToken = resolveWeComPlainToken(cfg);
            if (!isBlank(plainToken) && verifyWeComSignature(plainToken, timestamp, nonce, msgSignature)) {
                return echostr;
            }
        }
        throw new BusinessException("A0220", "企业微信回调 URL 签名验证失败");
    }

    /**
     * 统一入口：处理飞书 / 钉钉 / 企业微信 HR 通讯录变更 POST Webhook 事件。
     */
    public Map<String, Object> handleWebhook(String provider,
                                             String rawBody,
                                             Map<String, String> headers,
                                             Map<String, String> queryParams) {
        String normProvider = provider != null ? provider.trim().toLowerCase(Locale.ROOT) : "";
        if (!PROVIDER_FEISHU.equals(normProvider)
                && !PROVIDER_DINGTALK.equals(normProvider)
                && !PROVIDER_WECOM.equals(normProvider)) {
            throw new BusinessException("A0400", "不支持的 HR 通讯录回调来源：" + provider);
        }

        String safeBody = rawBody != null ? rawBody : "";
        Map<String, String> hdrs = normalizeHeaderMap(headers);
        Map<String, String> qps = queryParams != null ? queryParams : Collections.emptyMap();

        HrDirectorySyncConfig matchedCfg = authenticateWebhookTenant(normProvider, safeBody, hdrs, qps);
        String tenantId = (matchedCfg.getTenantId() != null && !matchedCfg.getTenantId().isBlank())
                ? matchedCfg.getTenantId().trim() : "1";

        String prevTenant = TenantContextHolder.getTenantId();
        TenantContextHolder.setTenantId(tenantId);
        try {
            return switch (normProvider) {
                case PROVIDER_FEISHU -> processFeishuPayload(safeBody);
                case PROVIDER_DINGTALK -> processDingTalkPayload(safeBody);
                case PROVIDER_WECOM -> processWeComPayload(safeBody);
                default -> throw new BusinessException("A0400", "不支持的回调来源：" + provider);
            };
        } finally {
            if (prevTenant != null) {
                TenantContextHolder.setTenantId(prevTenant);
            } else {
                TenantContextHolder.clear();
            }
        }
    }

    private HrDirectorySyncConfig authenticateWebhookTenant(String provider,
                                                            String rawBody,
                                                            Map<String, String> hdrs,
                                                            Map<String, String> qps) {
        List<HrDirectorySyncConfig> candidates = loadEnabledConfigs();
        if (candidates.isEmpty()) {
            throw new BusinessException("A0220", "企业通讯录同步尚未启用");
        }

        JsonNode jsonNode = tryParseJson(rawBody);
        for (HrDirectorySyncConfig cfg : candidates) {
            if (PROVIDER_FEISHU.equals(provider)) {
                if (!Boolean.TRUE.equals(cfg.getFeishuWebhookEnabled())) continue;
                String sig = firstNonBlank(hdrs.get("x-lark-signature"), qps.get("signature"));
                String ts = firstNonBlank(hdrs.get("x-lark-request-timestamp"), qps.get("timestamp"));
                String nonce = firstNonBlank(hdrs.get("x-lark-request-nonce"), qps.get("nonce"));
                String encKey = decryptQuietly(cfg.getFeishuEncryptKeyCipher());

                boolean sigValid = !isBlank(encKey) && !isBlank(sig)
                        && verifyFeishuSignature(ts, nonce, encKey, rawBody, sig);
                String bodyToken = extractFeishuToken(jsonNode);
                boolean tokenValid = !isBlank(bodyToken)
                        && verifyFeishuTokenConstantTime(bodyToken, cfg.getFeishuVerifyTokenHash());

                if (sigValid || tokenValid) {
                    return cfg;
                }
            } else if (PROVIDER_DINGTALK.equals(provider)) {
                if (!Boolean.TRUE.equals(cfg.getDingtalkWebhookEnabled())) continue;
                String ts = firstNonBlank(hdrs.get("timestamp"), hdrs.get("x-dingtalk-timestamp"), qps.get("timestamp"));
                String sign = firstNonBlank(hdrs.get("sign"), hdrs.get("x-dingtalk-sign"), qps.get("sign"));
                String secret = decryptQuietly(cfg.getDingtalkSecretCipher());
                if (!isBlank(secret) && verifyDingTalkSignature(ts, secret, sign)) {
                    return cfg;
                }
            } else if (PROVIDER_WECOM.equals(provider)) {
                if (!Boolean.TRUE.equals(cfg.getWecomWebhookEnabled())) continue;
                String sig = firstNonBlank(qps.get("msg_signature"), qps.get("signature"), hdrs.get("x-wecom-signature"));
                String ts = firstNonBlank(qps.get("timestamp"), hdrs.get("x-wecom-timestamp"));
                String nonce = firstNonBlank(qps.get("nonce"), hdrs.get("x-wecom-nonce"));
                String plainToken = resolveWeComPlainToken(cfg);
                if (!isBlank(plainToken) && verifyWeComSignature(plainToken, ts, nonce, sig)) {
                    return cfg;
                }
                String presentedToken = firstNonBlank(hdrs.get("x-wecom-token"), qps.get("token"));
                if (!isBlank(presentedToken) && verifyFeishuTokenConstantTime(presentedToken, cfg.getWecomTokenHash())) {
                    return cfg;
                }
            }
        }
        throw new BusinessException("A0220", "HR 通讯录回调签名或验证令牌校验失败");
    }

    private Map<String, Object> processFeishuPayload(String rawBody) {
        JsonNode root = parseJsonOrThrow(rawBody);
        String reqType = root.path("type").asText("");
        if ("url_verification".equalsIgnoreCase(reqType)) {
            String challenge = root.path("challenge").asText("");
            Map<String, Object> challengeResp = new LinkedHashMap<>();
            challengeResp.put("challenge", challenge);
            challengeResp.put("_rawChallenge", true);
            return challengeResp;
        }

        String eventType = firstNonBlank(
                root.path("header").path("event_type").asText(""),
                root.path("event").path("type").asText(""),
                root.path("eventType").asText("")
        );
        JsonNode eventNode = root.has("event") ? root.path("event") : root;
        JsonNode objNode = eventNode.has("object") ? eventNode.path("object") : eventNode;

        List<String> identifiers = collectNonBlank(
                objNode.path("user_id").asText(""),
                objNode.path("open_id").asText(""),
                objNode.path("union_id").asText(""),
                objNode.path("email").asText(""),
                objNode.path("username").asText(""),
                eventNode.path("user_id").asText("")
        );
        String newDept = extractDepartmentFromNode(objNode);
        String newGroup = firstNonBlank(
                objNode.path("resourceGroup").asText(""),
                objNode.path("resource_group").asText("")
        );

        return dispatchNormalizedHrEvent(PROVIDER_FEISHU, eventType, identifiers, newDept, newGroup);
    }

    private Map<String, Object> processDingTalkPayload(String rawBody) {
        JsonNode root = parseJsonOrThrow(rawBody);
        String eventType = firstNonBlank(
                root.path("EventType").asText(""),
                root.path("eventType").asText(""),
                root.path("type").asText("")
        );

        List<String> identifiers = new ArrayList<>();
        extractStringOrArray(root.get("UserId"), identifiers);
        extractStringOrArray(root.get("userId"), identifiers);
        extractStringOrArray(root.get("userIds"), identifiers);
        String single = firstNonBlank(root.path("username").asText(""), root.path("email").asText(""), root.path("unionId").asText(""));
        if (!isBlank(single) && !identifiers.contains(single)) {
            identifiers.add(single);
        }

        String newDept = extractDepartmentFromNode(root);
        String newGroup = firstNonBlank(
                root.path("resourceGroup").asText(""),
                root.path("resource_group").asText("")
        );
        return dispatchNormalizedHrEvent(PROVIDER_DINGTALK, eventType, identifiers, newDept, newGroup);
    }

    private Map<String, Object> processWeComPayload(String rawBody) {
        String trimmed = rawBody.trim();
        String eventType;
        List<String> identifiers = new ArrayList<>();
        String newDept = null;
        String newGroup = null;

        if (trimmed.startsWith("<")) {
            // 安全正则提取企业微信 XML 通讯录变更字段（不实例化 XML 解析器，彻底杜绝 XXE）
            eventType = extractRegexGroup(XML_CHANGE_TYPE, trimmed);
            String uid = extractRegexGroup(XML_USER_ID, trimmed);
            if (!isBlank(uid)) identifiers.add(uid);
            newDept = extractRegexGroup(XML_DEPARTMENT, trimmed);
        } else {
            JsonNode root = parseJsonOrThrow(rawBody);
            eventType = firstNonBlank(
                    root.path("ChangeType").asText(""),
                    root.path("changeType").asText(""),
                    root.path("eventType").asText("")
            );
            String uid = firstNonBlank(
                    root.path("UserID").asText(""),
                    root.path("userId").asText(""),
                    root.path("username").asText(""),
                    root.path("email").asText("")
            );
            if (!isBlank(uid)) identifiers.add(uid);
            newDept = extractDepartmentFromNode(root);
            newGroup = firstNonBlank(root.path("resourceGroup").asText(""), root.path("resource_group").asText(""));
        }
        return dispatchNormalizedHrEvent(PROVIDER_WECOM, eventType, identifiers, newDept, newGroup);
    }

    private Map<String, Object> dispatchNormalizedHrEvent(String provider,
                                                          String eventType,
                                                          List<String> userIdentifiers,
                                                          String newDept,
                                                          String newGroup) {
        String normEvent = eventType != null ? eventType.trim().toLowerCase(Locale.ROOT) : "";
        String actor = "hr_webhook:" + provider;
        boolean isLeaver = "contact.user.deleted_v3".equals(normEvent)
                || "user_leave_org".equals(normEvent)
                || "delete_user".equals(normEvent);
        boolean isMover = "contact.user.updated_v3".equals(normEvent)
                || "user_modify_org".equals(normEvent)
                || "update_user".equals(normEvent);

        int processed = 0;
        List<String> affectedUsers = new ArrayList<>();
        List<String> eventActions = new ArrayList<>();

        if (isLeaver || isMover) {
            Set<Long> seenUserIds = new LinkedHashSet<>();
            for (String ident : userIdentifiers) {
                SysUser user = findLocalUserByHrIdentifier(provider, ident);
                if (user == null || (user.getId() != null && !seenUserIds.add(user.getId()))) {
                    continue;
                }
                if (isLeaver) {
                    ScimLifecycleEvent evt = scimLifecycleService != null
                            ? scimLifecycleService.handleLeaver(user, actor, null)
                            : null;
                    affectedUsers.add(user.getUsername());
                    if (evt != null && evt.getActionsTaken() != null) eventActions.add(evt.getActionsTaken());
                    processed++;
                } else {
                    String oldDept = user.getDepartment();
                    String oldGroup = user.getResourceGroup();
                    String targetDept = !isBlank(newDept) ? newDept.trim() : oldDept;
                    String targetGroup = !isBlank(newGroup) ? newGroup.trim() : oldGroup;
                    if (!Objects.equals(oldDept, targetDept) || !Objects.equals(oldGroup, targetGroup)) {
                        ScimLifecycleEvent evt = scimLifecycleService != null
                                ? scimLifecycleService.handleMover(user, oldDept, targetDept, oldGroup, targetGroup, actor)
                                : null;
                        affectedUsers.add(user.getUsername());
                        if (evt != null && evt.getActionsTaken() != null) eventActions.add(evt.getActionsTaken());
                        processed++;
                    }
                }
            }
        }

        String summary = String.format("provider=%s, event=%s, processed=%d, users=%s",
                provider, normEvent, processed, affectedUsers);
        recordAuditSafe(actor, "HR_WEBHOOK_EVENT", summary);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("provider", provider);
        resp.put("eventType", eventType);
        resp.put("action", isLeaver ? "LEAVER" : (isMover ? "MOVER" : "IGNORED"));
        resp.put("processedCount", processed);
        resp.put("affectedUsers", affectedUsers);
        resp.put("actions", eventActions);
        resp.put("receivedAt", UTC_ISO.format(Instant.now()));
        return resp;
    }

    private SysUser findLocalUserByHrIdentifier(String provider, String identifier) {
        if (isBlank(identifier) || sysUserMapper == null) return null;
        String id = identifier.trim();

        String providerCol = switch (provider) {
            case PROVIDER_FEISHU -> "feishu";
            case PROVIDER_DINGTALK -> "dingtalk";
            case PROVIDER_WECOM -> "work_wechat";
            default -> null;
        };
        if (providerCol != null) {
            SysUser matched = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq(providerCol, id).last("LIMIT 1"));
            if (matched != null) return matched;
        }
        SysUser byExt = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("external_id", id).last("LIMIT 1"));
        if (byExt != null) return byExt;

        SysUser byUsername = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("username", id).last("LIMIT 1"));
        if (byUsername != null) return byUsername;

        if (id.contains("@")) {
            return sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("email", id).last("LIMIT 1"));
        }
        return null;
    }

    // =========================================================================
    // 4. 定时 & 手动 LDAP/AD 增量同步
    // =========================================================================

    /**
     * 每 10 分钟检查各租户 LDAP/AD 同步周期，到期则触发增量目录同步。
     */
    @Scheduled(fixedDelay = 600_000L)
    public void scheduledLdapSync() {
        List<HrDirectorySyncConfig> configs = loadEnabledConfigs();
        if (configs.isEmpty()) return;

        long nowMs = System.currentTimeMillis();
        for (HrDirectorySyncConfig cfg : configs) {
            if (!Boolean.TRUE.equals(cfg.getLdapSyncEnabled())) continue;
            int intervalMin = (cfg.getLdapSyncIntervalMinutes() != null && cfg.getLdapSyncIntervalMinutes() >= 5)
                    ? cfg.getLdapSyncIntervalMinutes() : 30;
            if (cfg.getLastSyncAt() != null && (nowMs - cfg.getLastSyncAt().getTime()) < intervalMin * 60_000L) {
                continue;
            }
            String tenantId = (cfg.getTenantId() != null && !cfg.getTenantId().isBlank())
                    ? cfg.getTenantId().trim() : "1";
            TenantContextHolder.setTenantId(tenantId);
            try {
                runLdapIncrementalSync("scheduler");
            } catch (Exception ex) {
                log.warn("[HR-Sync] Scheduled LDAP sync failed for tenant {}: {}", tenantId, ex.getMessage());
            } finally {
                TenantContextHolder.clear();
            }
        }
    }

    /**
     * 执行一次 LDAP/AD 目录增量比对同步：识别已禁用 (userAccountControl &amp; 0x0002)、已删除 DN 及部门变更。
     */
    public Map<String, Object> runLdapIncrementalSync(String actor) {
        String safeActor = !isBlank(actor) ? actor.trim() : "scheduler";
        EnterpriseSsoService.LdapConfig ldap = null;
        if (enterpriseSsoService != null) {
            EnterpriseSsoService.EnterpriseAuthConfig authCfg = enterpriseSsoService.getConfig(false);
            if (authCfg != null) {
                ldap = authCfg.getLdap();
            }
        }
        if (ldap == null || !Boolean.TRUE.equals(ldap.getEnabled()) || isBlank(ldap.getUrl())) {
            String summary = "LDAP/AD 企业目录认证尚未启用，跳过本次增量同步";
            updateSyncCheckpoint(summary);
            Map<String, Object> skipped = new LinkedHashMap<>();
            skipped.put("status", "SKIPPED");
            skipped.put("summary", summary);
            skipped.put("leaversProcessed", 0);
            skipped.put("moversProcessed", 0);
            skipped.put("syncedAt", UTC_ISO.format(Instant.now()));
            return skipped;
        }

        Map<String, LdapDirectoryEntry> ldapByUsername = new LinkedHashMap<>();
        Map<String, LdapDirectoryEntry> ldapByDn = new LinkedHashMap<>();
        fetchLdapDirectorySnapshot(ldap, ldapByUsername, ldapByDn);

        List<SysUser> localLdapUsers = sysUserMapper.selectList(
                new QueryWrapper<SysUser>().eq("auth_source", "LDAP"));
        if (localLdapUsers == null) {
            localLdapUsers = Collections.emptyList();
        }

        Map<String, Object> report = reconcileLdapSnapshot(localLdapUsers, ldapByUsername, ldapByDn, safeActor);
        String summary = String.valueOf(report.get("summary"));
        updateSyncCheckpoint(summary);
        recordAuditSafe("ldap_sync:" + safeActor, "HR_LDAP_SYNC", summary);
        return report;
    }

    /**
     * 纯比对逻辑（可离线单元测试）：比对本地 LDAP 用户与目录快照，触发 Leaver / Mover 处置。
     */
    public Map<String, Object> reconcileLdapSnapshot(List<SysUser> localLdapUsers,
                                                     Map<String, LdapDirectoryEntry> ldapByUsername,
                                                     Map<String, LdapDirectoryEntry> ldapByDn,
                                                     String actor) {
        String lifecycleActor = "ldap_sync:" + (!isBlank(actor) ? actor.trim() : "scheduler");
        int scanned = 0;
        int leavers = 0;
        int movers = 0;
        List<String> leaverUsers = new ArrayList<>();
        List<String> moverUsers = new ArrayList<>();

        if (localLdapUsers != null) {
            for (SysUser user : localLdapUsers) {
                if (user == null || isBlank(user.getUsername())) continue;
                scanned++;
                boolean activeLocally = !Integer.valueOf(0).equals(user.getStatus());

                LdapDirectoryEntry entry = null;
                if (!isBlank(user.getExternalId()) && ldapByDn != null) {
                    entry = ldapByDn.get(user.getExternalId().trim().toLowerCase(Locale.ROOT));
                }
                if (entry == null && ldapByUsername != null) {
                    entry = ldapByUsername.get(user.getUsername().trim().toLowerCase(Locale.ROOT));
                }

                // 1. 目录中已删除 DN 或 AD userAccountControl 包含禁用标志位 0x0002 -> 触发离职处置
                if (entry == null || entry.isAccountDisabled()) {
                    if (activeLocally) {
                        if (scimLifecycleService != null) {
                            scimLifecycleService.handleLeaver(user, lifecycleActor, null);
                        }
                        leavers++;
                        leaverUsers.add(user.getUsername());
                    }
                    continue;
                }

                // 2. 活跃用户部门发生变动 -> 触发转岗处置
                if (activeLocally && !isBlank(entry.department())
                        && !entry.department().trim().equals(nonNull(user.getDepartment()).trim())) {
                    if (scimLifecycleService != null) {
                        scimLifecycleService.handleMover(
                                user,
                                user.getDepartment(),
                                entry.department().trim(),
                                user.getResourceGroup(),
                                user.getResourceGroup(),
                                lifecycleActor);
                    }
                    movers++;
                    moverUsers.add(user.getUsername());
                }
            }
        }

        String summary = String.format("LDAP/AD 增量同步完成：扫描本地目录用户 %d 人，发现目录条目 %d 条，自动离职处置 %d 人，转岗处置 %d 人",
                scanned,
                ldapByUsername != null ? ldapByUsername.size() : 0,
                leavers,
                movers);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("status", "SUCCESS");
        report.put("scannedLocalUsers", scanned);
        report.put("directoryEntries", ldapByUsername != null ? ldapByUsername.size() : 0);
        report.put("leaversProcessed", leavers);
        report.put("moversProcessed", movers);
        report.put("leaverUsers", leaverUsers);
        report.put("moverUsers", moverUsers);
        report.put("summary", summary);
        report.put("syncedAt", UTC_ISO.format(Instant.now()));
        return report;
    }

    private void fetchLdapDirectorySnapshot(EnterpriseSsoService.LdapConfig ldap,
                                            Map<String, LdapDirectoryEntry> byUsername,
                                            Map<String, LdapDirectoryEntry> byDn) {
        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, ldap.getUrl().trim());
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        if (!isBlank(ldap.getBindDn())) env.put(Context.SECURITY_PRINCIPAL, ldap.getBindDn().trim());
        if (ldap.getBindPassword() != null) env.put(Context.SECURITY_CREDENTIALS, ldap.getBindPassword());
        env.put("com.sun.jndi.ldap.connect.timeout", "5000");
        env.put("com.sun.jndi.ldap.read.timeout", "10000");

        DirContext ctx = null;
        try {
            ctx = new InitialDirContext(env);
            SearchControls sc = new SearchControls();
            sc.setSearchScope(SearchControls.SUBTREE_SCOPE);
            sc.setCountLimit(10_000);
            sc.setTimeLimit(15_000);
            sc.setReturningAttributes(new String[]{
                    "uid", "sAMAccountName", "cn", "displayName", "mail",
                    "department", "ou", "userAccountControl", "distinguishedName"
            });

            String filter = "(|(uid=*)(sAMAccountName=*)(objectClass=inetOrgPerson)(objectClass=user))";
            NamingEnumeration<SearchResult> results = ctx.search(
                    ldap.getBaseDn() != null ? ldap.getBaseDn().trim() : "", filter, sc);
            while (results.hasMore()) {
                SearchResult sr = results.next();
                String dn = sr.getNameInNamespace();
                Attributes attrs = sr.getAttributes();
                String username = firstNonBlank(
                        attrString(attrs, "sAMAccountName"),
                        attrString(attrs, "uid"),
                        attrString(attrs, "cn"));
                String displayName = firstNonBlank(attrString(attrs, "displayName"), attrString(attrs, "cn"), username);
                String email = attrString(attrs, "mail");
                String department = firstNonBlank(attrString(attrs, "department"), attrString(attrs, "ou"));
                int uac = parseInt(attrString(attrs, "userAccountControl"), 0);

                LdapDirectoryEntry entry = new LdapDirectoryEntry(dn, username, displayName, email, department, uac);
                if (!isBlank(dn)) {
                    byDn.put(dn.trim().toLowerCase(Locale.ROOT), entry);
                }
                if (!isBlank(username)) {
                    byUsername.put(username.trim().toLowerCase(Locale.ROOT), entry);
                }
            }
        } catch (Exception e) {
            throw new BusinessException("A0500", "连接 LDAP/AD 目录执行增量同步失败：" + truncate(e.getMessage(), 240));
        } finally {
            if (ctx != null) {
                try {
                    ctx.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void updateSyncCheckpoint(String summary) {
        if (configMapper == null) return;
        try {
            String tenantId = resolveTenantId();
            HrDirectorySyncConfig existing = configMapper.selectOne(
                    new QueryWrapper<HrDirectorySyncConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
            Date now = new Date();
            if (existing == null) {
                HrDirectorySyncConfig created = defaultConfig(tenantId);
                created.setLastSyncAt(now);
                created.setLastSyncSummary(truncate(summary, 500));
                created.setUpdatedAt(now);
                configMapper.insert(created);
            } else {
                existing.setLastSyncAt(now);
                existing.setLastSyncSummary(truncate(summary, 500));
                configMapper.updateById(existing);
            }
        } catch (Exception e) {
            log.debug("[HR-Sync] Persist sync checkpoint skipped: {}", e.getMessage());
        }
    }

    // =========================================================================
    // 内部工具方法
    // =========================================================================

    private List<HrDirectorySyncConfig> loadEnabledConfigs() {
        if (configMapper == null) return Collections.emptyList();
        List<HrDirectorySyncConfig> enabled = configMapper.selectAllEnabledIgnoreTenant();
        if (enabled != null && !enabled.isEmpty()) {
            return enabled;
        }
        HrDirectorySyncConfig fallback = configMapper.selectOne(
                new QueryWrapper<HrDirectorySyncConfig>().eq("enabled", true).last("LIMIT 1"));
        return fallback != null ? List.of(fallback) : Collections.emptyList();
    }

    private String resolveWeComPlainToken(HrDirectorySyncConfig cfg) {
        if (cfg == null || isBlank(cfg.getWecomTokenHash())) return null;
        String stored = cfg.getWecomTokenHash().trim();
        if (dbCredentialCrypto != null && dbCredentialCrypto.isEncryptedFormat(stored)) {
            return decryptQuietly(stored);
        }
        return null;
    }

    private String decryptQuietly(String cipher) {
        if (isBlank(cipher) || dbCredentialCrypto == null) return null;
        try {
            return dbCredentialCrypto.decrypt(cipher.trim());
        } catch (Exception e) {
            log.debug("[HR-Sync] Decrypt secret failed: {}", e.getMessage());
            return null;
        }
    }

    private JsonNode tryParseJson(String raw) {
        if (isBlank(raw)) return null;
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ignored) {
            return null;
        }
    }

    private JsonNode parseJsonOrThrow(String raw) {
        JsonNode node = tryParseJson(raw);
        if (node == null || node.isMissingNode()) {
            throw new BusinessException("A0400", "回调请求体不是合法的 JSON 格式");
        }
        return node;
    }

    private static String extractFeishuToken(JsonNode root) {
        if (root == null) return null;
        return firstNonBlank(
                root.path("header").path("token").asText(""),
                root.path("token").asText("")
        );
    }

    private static String extractDepartmentFromNode(JsonNode node) {
        if (node == null) return null;
        String direct = firstNonBlank(
                node.path("newDepartment").asText(""),
                node.path("department").asText(""),
                node.path("deptName").asText(""),
                node.path("department_name").asText("")
        );
        if (!isBlank(direct)) return direct;
        JsonNode deptIds = node.get("department_ids");
        if (deptIds == null) deptIds = node.get("Department");
        if (deptIds == null) deptIds = node.get("deptIdList");
        if (deptIds != null && deptIds.isArray() && !deptIds.isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode item : deptIds) {
                String val = item.asText("").trim();
                if (!val.isEmpty()) parts.add(val);
            }
            if (!parts.isEmpty()) {
                return String.join(",", parts);
            }
        }
        return null;
    }

    private static void extractStringOrArray(JsonNode node, List<String> out) {
        if (node == null || node.isNull()) return;
        if (node.isArray()) {
            for (JsonNode item : node) {
                String v = item.asText("").trim();
                if (!v.isEmpty() && !out.contains(v)) out.add(v);
            }
        } else {
            String v = node.asText("").trim();
            if (!v.isEmpty() && !out.contains(v)) out.add(v);
        }
    }

    private static List<String> collectNonBlank(String... values) {
        List<String> list = new ArrayList<>();
        if (values != null) {
            for (String v : values) {
                if (!isBlank(v) && !list.contains(v.trim())) {
                    list.add(v.trim());
                }
            }
        }
        return list;
    }

    private static String extractRegexGroup(Pattern pattern, String input) {
        Matcher m = pattern.matcher(input);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String attrString(Attributes attrs, String name) {
        if (attrs == null) return null;
        try {
            Attribute attr = attrs.get(name);
            if (attr != null && attr.get() != null) {
                return String.valueOf(attr.get()).trim();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static Map<String, String> normalizeHeaderMap(Map<String, String> headers) {
        Map<String, String> out = new HashMap<>();
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    out.put(e.getKey().trim().toLowerCase(Locale.ROOT), e.getValue().trim());
                }
            }
        }
        return out;
    }

    private static boolean isTimestampWithinWindow(String tsStr, long maxDriftMs) {
        try {
            long val = Long.parseLong(tsStr);
            long tsMs = val < 10_000_000_000L ? val * 1000L : val;
            return Math.abs(System.currentTimeMillis() - tsMs) <= maxDriftMs;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(nonNull(input).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha1Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            return HexFormat.of().formatHex(md.digest(nonNull(input).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    private static boolean constantTimeEqualsIgnoreCase(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(
                a.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                b.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    private static boolean constantTimeEqualsExact(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private static HrDirectorySyncConfig defaultConfig(String tenantId) {
        return normalizeConfig(HrDirectorySyncConfig.builder()
                .tenantId(tenantId)
                .enabled(false)
                .ldapSyncEnabled(false)
                .ldapSyncIntervalMinutes(30)
                .feishuWebhookEnabled(false)
                .dingtalkWebhookEnabled(false)
                .wecomWebhookEnabled(false)
                .build(), tenantId);
    }

    private static HrDirectorySyncConfig normalizeConfig(HrDirectorySyncConfig cfg, String tenantId) {
        if (isBlank(cfg.getTenantId())) cfg.setTenantId(tenantId);
        if (cfg.getEnabled() == null) cfg.setEnabled(false);
        if (cfg.getLdapSyncEnabled() == null) cfg.setLdapSyncEnabled(false);
        if (cfg.getLdapSyncIntervalMinutes() == null || cfg.getLdapSyncIntervalMinutes() < 5) {
            cfg.setLdapSyncIntervalMinutes(30);
        }
        if (cfg.getFeishuWebhookEnabled() == null) cfg.setFeishuWebhookEnabled(false);
        if (cfg.getDingtalkWebhookEnabled() == null) cfg.setDingtalkWebhookEnabled(false);
        if (cfg.getWecomWebhookEnabled() == null) cfg.setWecomWebhookEnabled(false);
        cfg.setHasFeishuEncryptKey(!isBlank(cfg.getFeishuEncryptKeyCipher()));
        cfg.setHasFeishuVerifyToken(!isBlank(cfg.getFeishuVerifyTokenHash()));
        cfg.setHasDingtalkSecret(!isBlank(cfg.getDingtalkSecretCipher()));
        cfg.setHasWecomToken(!isBlank(cfg.getWecomTokenHash()));

        Map<String, String> endpoints = new LinkedHashMap<>();
        endpoints.put(PROVIDER_FEISHU, "/api/v1/hr/webhook/feishu");
        endpoints.put(PROVIDER_DINGTALK, "/api/v1/hr/webhook/dingtalk");
        endpoints.put(PROVIDER_WECOM, "/api/v1/hr/webhook/wecom");
        cfg.setWebhookEndpoints(endpoints);
        return cfg;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (!isBlank(v)) return v.trim();
        }
        return null;
    }

    private static String asTrimmedString(Object v) {
        return v == null ? null : String.valueOf(v).trim();
    }

    private static int parseInt(Object v, int fallback) {
        if (v == null) return fallback;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(v, max));
    }

    private static boolean parseBoolean(Object v, boolean fallback) {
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
        return (user != null && !isBlank(user.getUsername())) ? user.getUsername().trim() : "admin";
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [HR-SYNC] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append HR directory sync audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }
}
