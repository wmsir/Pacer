package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.StepUpVerificationLogMapper;
import com.wmdb.mapper.UserPasskeyCredentialMapper;
import com.wmdb.model.ComplianceTriadConfig;
import com.wmdb.model.StepUpVerificationLog;
import com.wmdb.model.SysUser;
import com.wmdb.model.UserPasskeyCredential;
import com.wmdb.utils.BoundedTtlCache;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 纯 JDK 17 WebAuthn Level 2 通行密钥 (Passkey / FIDO2) 注册与高危操作二次核验服务（P4）
 * <p>
 * 1. 支持 ES256 (ECDSA P-256) 与 RS256 (RSA >= 2048-bit) 公钥注册与断言验签；
 * 2. 严格校验 clientDataJSON 类型、一次性 32 字节防重放挑战、Origin 一致性、authenticatorData RP-ID SHA-256、
 *    用户存在标志位 (UP) 与签名计数器单调递增（防设备克隆与重放）；
 * 3. 断言核验通过后签发与 {@link StepUpMfaService} 完全兼容的 {@code X-Pacer-Step-Up} 短期令牌并落库审计。
 * </p>
 */
@Slf4j
@Service
public class WebAuthnPasskeyService {

    public static final String ALG_ES256 = "ES256";
    public static final String ALG_RS256 = "RS256";
    public static final String VERIFY_METHOD_PASSKEY = "PASSKEY";

    private static final long CHALLENGE_TTL_MS = 300_000L; // 5 分钟
    private static final int MIN_AUTH_DATA_LEN = 37;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final DateTimeFormatter UTC_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final UserPasskeyCredentialMapper passkeyMapper;
    private final StepUpVerificationLogMapper stepUpLogMapper;
    private final TriadComplianceService triadComplianceService;
    private final ObjectMapper objectMapper;
    private final AuditChainService auditChainService;

    private final BoundedTtlCache<String, RegistrationChallenge> registrationChallenges =
            new BoundedTtlCache<>(10_000, CHALLENGE_TTL_MS);
    private final BoundedTtlCache<String, AssertionChallenge> assertionChallenges =
            new BoundedTtlCache<>(10_000, CHALLENGE_TTL_MS);

    @Autowired
    public WebAuthnPasskeyService(UserPasskeyCredentialMapper passkeyMapper,
                                  StepUpVerificationLogMapper stepUpLogMapper,
                                  TriadComplianceService triadComplianceService,
                                  ObjectMapper objectMapper,
                                  @Lazy @Autowired(required = false) AuditChainService auditChainService) {
        this.passkeyMapper = passkeyMapper;
        this.stepUpLogMapper = stepUpLogMapper;
        this.triadComplianceService = triadComplianceService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.auditChainService = auditChainService;
    }

    /**
     * 发起 Passkey 注册挑战，返回标准 PublicKeyCredentialCreationOptions JSON。
     */
    public Map<String, Object> beginRegistration(SysUser user, String rpId, String origin) {
        assertAuthenticated(user);
        String tenantId = resolveTenantId();
        String username = user.getUsername().trim();
        String effOrigin = normalizeOrigin(origin, rpId);
        String effRpId = normalizeRpId(rpId, effOrigin);

        String challenge = generateBase64UrlToken(32);
        registrationChallenges.put(
                challengeCacheKey(tenantId, username, challenge),
                new RegistrationChallenge(challenge, effRpId, effOrigin, System.currentTimeMillis()),
                CHALLENGE_TTL_MS
        );

        List<UserPasskeyCredential> existing = listMyCredentials(user);
        List<Map<String, Object>> excludeCreds = new ArrayList<>();
        for (UserPasskeyCredential c : existing) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", c.getCredentialId());
            item.put("type", "public-key");
            excludeCreds.add(item);
        }

        Map<String, Object> rpMap = new LinkedHashMap<>();
        rpMap.put("id", effRpId);
        rpMap.put("name", "稳骥 Pacer");

        Map<String, Object> userMap = new LinkedHashMap<>();
        userMap.put("id", Base64.getUrlEncoder().withoutPadding().encodeToString(username.getBytes(StandardCharsets.UTF_8)));
        userMap.put("name", username);
        userMap.put("displayName", StringUtils.hasText(user.getRealName()) ? user.getRealName().trim() : username);

        Map<String, Object> authSelection = new LinkedHashMap<>();
        authSelection.put("residentKey", "preferred");
        authSelection.put("userVerification", "preferred");

        Map<String, Object> options = new LinkedHashMap<>();
        options.put("challenge", challenge);
        options.put("rp", rpMap);
        options.put("user", userMap);
        options.put("pubKeyCredParams", List.of(
                Map.of("type", "public-key", "alg", -7),
                Map.of("type", "public-key", "alg", -257)
        ));
        options.put("timeout", CHALLENGE_TTL_MS);
        options.put("attestation", "none");
        options.put("authenticatorSelection", authSelection);
        options.put("excludeCredentials", excludeCreds);
        options.put("origin", effOrigin);
        return options;
    }

    /**
     * 完成 Passkey 注册校验并持久化公钥凭证。
     */
    public UserPasskeyCredential finishRegistration(SysUser user,
                                                    String credentialId,
                                                    String publicKeySpkiB64,
                                                    String algorithm,
                                                    String clientDataJsonB64,
                                                    String authenticatorDataB64,
                                                    String deviceName,
                                                    String transports) {
        assertAuthenticated(user);
        if (!StringUtils.hasText(credentialId)
                || !StringUtils.hasText(publicKeySpkiB64)
                || !StringUtils.hasText(clientDataJsonB64)
                || !StringUtils.hasText(authenticatorDataB64)) {
            throw new BusinessException("A0400", "通行密钥注册参数不完整，缺少凭证标识、公钥或认证器数据");
        }

        String tenantId = resolveTenantId();
        String username = user.getUsername().trim();
        String cleanCredId = credentialId.trim();
        if (cleanCredId.length() > 255) {
            throw new BusinessException("A0400", "通行密钥凭证标识长度超限");
        }

        // 1. 解析并校验 clientDataJSON
        byte[] clientDataBytes = decodeBase64Flexible(clientDataJsonB64, "clientDataJSON");
        JsonNode clientData = parseJson(clientDataBytes, "clientDataJSON");
        String type = clientData.path("type").asText("");
        String challenge = clientData.path("challenge").asText("");
        String actualOrigin = clientData.path("origin").asText("");

        if (!"webauthn.create".equals(type)) {
            throw new BusinessException("A0403", "通行密钥注册类型校验失败，期望 webauthn.create");
        }
        RegistrationChallenge pending = registrationChallenges.remove(challengeCacheKey(tenantId, username, challenge));
        if (pending == null) {
            throw new BusinessException("A0403", "通行密钥注册挑战已过期或无效，请重新发起注册");
        }
        if (!originsMatch(pending.origin(), actualOrigin)) {
            throw new BusinessException("A0403", "通行密钥注册来源 Origin 校验不匹配，已拒绝绑定");
        }

        // 2. 校验 authenticatorData（RP-ID SHA-256 + UP 位 + 初始 signCount）
        byte[] authData = decodeBase64Flexible(authenticatorDataB64, "authenticatorData");
        long initialSignCount = validateAuthenticatorDataAndExtractSignCount(authData, pending.rpId());

        // 3. 解析并验证 SPKI 公钥（ES256 P-256 或 RS256 >= 2048-bit）
        String normAlg = normalizeAlgorithm(algorithm);
        byte[] spkiBytes = decodeBase64Flexible(publicKeySpkiB64, "publicKeySpki");
        parseAndValidatePublicKey(spkiBytes, normAlg);
        String canonicalSpki = Base64.getEncoder().encodeToString(spkiBytes);

        // 4. 校验 credentialId 全局唯一性
        UserPasskeyCredential dup = passkeyMapper.selectOne(new QueryWrapper<UserPasskeyCredential>()
                .eq("credential_id", cleanCredId)
                .last("LIMIT 1"));
        if (dup != null) {
            throw new BusinessException("A0400", "该通行密钥凭证已被注册，请勿重复绑定");
        }

        Date now = new Date();
        UserPasskeyCredential cred = UserPasskeyCredential.builder()
                .tenantId(tenantId)
                .username(username)
                .credentialId(cleanCredId)
                .publicKeySpki(canonicalSpki)
                .algorithm(normAlg)
                .signCount(initialSignCount)
                .deviceName(StringUtils.hasText(deviceName) ? trimNullable(deviceName, 128) : "安全密钥 / Passkey")
                .transports(trimNullable(transports, 128))
                .createdAt(now)
                .build();
        passkeyMapper.insert(cred);

        recordAuditSafe(username, "PASSKEY_REGISTERED",
                String.format("credId=%s, alg=%s, device=%s", cleanCredId, normAlg, cred.getDeviceName()));
        return cred;
    }

    /**
     * 发起高危操作 Passkey 二次核验断言挑战。
     */
    public Map<String, Object> beginStepUpAssertion(SysUser user, String actionCode, String targetRef,
                                                    String rpId, String origin) {
        assertAuthenticated(user);
        String normAction = normalizeActionCode(actionCode);
        String cleanTarget = trimNullable(targetRef, 255);
        List<UserPasskeyCredential> creds = listMyCredentials(user);
        if (creds.isEmpty()) {
            throw new BusinessException("A0400", "当前账号尚未绑定 Passkey 通行密钥，请先在个人安全设置中完成注册");
        }

        String tenantId = resolveTenantId();
        String username = user.getUsername().trim();
        String effOrigin = normalizeOrigin(origin, rpId);
        String effRpId = normalizeRpId(rpId, effOrigin);

        String challenge = generateBase64UrlToken(32);
        assertionChallenges.put(
                challengeCacheKey(tenantId, username, challenge),
                new AssertionChallenge(challenge, effRpId, effOrigin, normAction, cleanTarget, System.currentTimeMillis()),
                CHALLENGE_TTL_MS
        );

        List<Map<String, Object>> allowCreds = new ArrayList<>();
        for (UserPasskeyCredential c : creds) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", c.getCredentialId());
            item.put("type", "public-key");
            if (StringUtils.hasText(c.getTransports())) {
                List<String> tr = new ArrayList<>();
                for (String t : c.getTransports().split("[,;\\s]+")) {
                    if (!t.isBlank()) tr.add(t.trim());
                }
                if (!tr.isEmpty()) {
                    item.put("transports", tr);
                }
            }
            allowCreds.add(item);
        }

        Map<String, Object> options = new LinkedHashMap<>();
        options.put("challenge", challenge);
        options.put("rpId", effRpId);
        options.put("timeout", CHALLENGE_TTL_MS);
        options.put("userVerification", "preferred");
        options.put("allowCredentials", allowCreds);
        options.put("actionCode", normAction);
        options.put("targetRef", cleanTarget);
        options.put("origin", effOrigin);
        return options;
    }

    /**
     * 校验 Passkey 断言签名与防克隆 signCount 单调性，并签发与 StepUpMfaService 完全兼容的 X-Pacer-Step-Up 令牌。
     */
    public Map<String, Object> verifyStepUpAssertion(SysUser user,
                                                     String credentialId,
                                                     String clientDataJsonB64,
                                                     String authenticatorDataB64,
                                                     String signatureB64,
                                                     String actionCode,
                                                     String targetRef,
                                                     String clientIp) {
        assertAuthenticated(user);
        if (!StringUtils.hasText(credentialId)
                || !StringUtils.hasText(clientDataJsonB64)
                || !StringUtils.hasText(authenticatorDataB64)
                || !StringUtils.hasText(signatureB64)) {
            throw new BusinessException("A0400", "通行密钥核验参数不完整");
        }

        String tenantId = resolveTenantId();
        String username = user.getUsername().trim();
        String cleanCredId = credentialId.trim();

        // 1. 解析并严格校验 clientDataJSON（消费一次性挑战）
        byte[] clientDataBytes = decodeBase64Flexible(clientDataJsonB64, "clientDataJSON");
        JsonNode clientData = parseJson(clientDataBytes, "clientDataJSON");
        String type = clientData.path("type").asText("");
        String challenge = clientData.path("challenge").asText("");
        String actualOrigin = clientData.path("origin").asText("");

        if (!"webauthn.get".equals(type)) {
            throw new BusinessException("A0403", "通行密钥断言类型校验失败，期望 webauthn.get");
        }
        AssertionChallenge pending = assertionChallenges.remove(challengeCacheKey(tenantId, username, challenge));
        if (pending == null) {
            throw new BusinessException("A0403", "通行密钥核验挑战已过期或已被使用，请重新发起核验");
        }
        if (!originsMatch(pending.origin(), actualOrigin)) {
            throw new BusinessException("A0403", "通行密钥断言来源 Origin 不匹配，已拒绝核验");
        }

        String effectiveAction = StringUtils.hasText(actionCode) ? normalizeActionCode(actionCode) : pending.actionCode();
        if (!pending.actionCode().equalsIgnoreCase(effectiveAction)) {
            throw new BusinessException("A0403", "通行密钥断言操作码与签发挑战不匹配");
        }
        String reqTarget = trimNullable(targetRef, 255);
        String effectiveTarget = pending.targetRef() != null ? pending.targetRef() : reqTarget;
        if (pending.targetRef() != null && reqTarget != null && !pending.targetRef().equals(reqTarget)) {
            throw new BusinessException("A0403", "通行密钥断言目标资源与签发挑战不匹配");
        }

        // 2. 加载归属当前用户的公钥凭证
        UserPasskeyCredential cred = passkeyMapper.selectOne(new QueryWrapper<UserPasskeyCredential>()
                .eq("tenant_id", tenantId)
                .eq("username", username)
                .eq("credential_id", cleanCredId)
                .last("LIMIT 1"));
        if (cred == null) {
            throw new BusinessException("A0403", "未找到归属当前用户的通行密钥凭证");
        }

        // 3. 校验 authenticatorData（RP-ID SHA-256 + UP 位 + signCount 单调递增防克隆）
        byte[] authData = decodeBase64Flexible(authenticatorDataB64, "authenticatorData");
        long newSignCount = validateAuthenticatorDataAndExtractSignCount(authData, pending.rpId());
        long storedSignCount = cred.getSignCount() != null ? cred.getSignCount() : 0L;
        if ((storedSignCount > 0L || newSignCount > 0L) && newSignCount <= storedSignCount) {
            log.warn("[Passkey] Anti-clone signCount regression blocked: user={}, credId={}, stored={}, incoming={}",
                    username, cleanCredId, storedSignCount, newSignCount);
            throw new BusinessException("A0403",
                    "安全拦截：检测到通行密钥签名计数器未单调递增（疑似重放或设备克隆），已拒绝核验");
        }

        // 4. 验签：Verify(publicKey, authenticatorData || SHA-256(clientDataJSON), signature)
        byte[] sigBytes = decodeBase64Flexible(signatureB64, "signature");
        byte[] clientDataHash = sha256Bytes(clientDataBytes);
        byte[] signedPayload = new byte[authData.length + clientDataHash.length];
        System.arraycopy(authData, 0, signedPayload, 0, authData.length);
        System.arraycopy(clientDataHash, 0, signedPayload, authData.length, clientDataHash.length);

        String alg = normalizeAlgorithm(cred.getAlgorithm());
        PublicKey publicKey = parseAndValidatePublicKey(decodeBase64Flexible(cred.getPublicKeySpki(), "publicKeySpki"), alg);
        if (!verifyCryptographicSignature(publicKey, alg, signedPayload, sigBytes)) {
            throw new BusinessException("A0403", "通行密钥数字签名验签失败，请求已被安全拦截");
        }

        // 5. 更新 signCount 与最近使用时间
        Date now = new Date();
        cred.setSignCount(newSignCount);
        cred.setLastUsedAt(now);
        passkeyMapper.updateById(cred);

        // 6. 按与 StepUpMfaService 100% 一致的 token_hash 协议签发短期 Step-Up 令牌并落库
        ComplianceTriadConfig cfg = triadComplianceService != null ? triadComplianceService.getConfig() : null;
        int ttlSeconds = (cfg != null && cfg.getStepUpTtlSeconds() != null && cfg.getStepUpTtlSeconds() >= 60)
                ? Math.min(cfg.getStepUpTtlSeconds(), 3600)
                : 300;
        String rawToken = generateBase64UrlToken(32);
        String tokenHash = StepUpMfaService.sha256Hex(rawToken);
        Date expiresAt = new Date(now.getTime() + ttlSeconds * 1000L);

        StepUpVerificationLog logRow = StepUpVerificationLog.builder()
                .tenantId(tenantId)
                .tokenHash(tokenHash)
                .username(username)
                .actionCode(effectiveAction)
                .targetRef(effectiveTarget)
                .verifyMethod(VERIFY_METHOD_PASSKEY)
                .verifiedAt(now)
                .expiresAt(expiresAt)
                .usedCount(0)
                .clientIp(trimNullable(clientIp, 64))
                .build();
        stepUpLogMapper.insert(logRow);

        recordAuditSafe(username, "STEP_UP_PASSKEY",
                String.format("action=%s, target=%s, credId=%s, signCount=%d, ttlSec=%d",
                        effectiveAction, effectiveTarget != null ? effectiveTarget : "*", cleanCredId, newSignCount, ttlSeconds));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("stepUpToken", rawToken);
        result.put("expiresAt", UTC_ISO.format(expiresAt.toInstant()));
        result.put("ttlSeconds", ttlSeconds);
        result.put("actionCode", effectiveAction);
        result.put("targetRef", effectiveTarget);
        result.put("verifyMethod", VERIFY_METHOD_PASSKEY);
        result.put("credentialId", cleanCredId);
        result.put("deviceName", cred.getDeviceName());
        result.put("signCount", newSignCount);
        return result;
    }

    /**
     * 列出当前用户已注册的 Passkey 凭证列表。
     */
    public List<UserPasskeyCredential> listMyCredentials(SysUser user) {
        assertAuthenticated(user);
        List<UserPasskeyCredential> list = passkeyMapper.selectList(new QueryWrapper<UserPasskeyCredential>()
                .eq("tenant_id", resolveTenantId())
                .eq("username", user.getUsername().trim())
                .orderByDesc("id"));
        return list != null ? list : Collections.emptyList();
    }

    /**
     * 删除当前用户本人名下的指定 Passkey 凭证。
     */
    public void deleteMyCredential(SysUser user, Long id) {
        assertAuthenticated(user);
        if (id == null) {
            throw new BusinessException("A0400", "凭证编号不能为空");
        }
        UserPasskeyCredential existing = passkeyMapper.selectById(id);
        if (existing == null) {
            throw new BusinessException("A0404", "通行密钥凭证不存在");
        }
        String username = user.getUsername().trim();
        String tenantId = resolveTenantId();
        if (!username.equalsIgnoreCase(existing.getUsername())
                || (StringUtils.hasText(existing.getTenantId()) && !tenantId.equals(existing.getTenantId().trim()))) {
            throw new BusinessException("A0301", "权限不足：仅允许管理本人名下的通行密钥");
        }
        passkeyMapper.deleteById(id);
        recordAuditSafe(username, "PASSKEY_DELETED",
                String.format("id=%d, credId=%s", id, existing.getCredentialId()));
    }

    // =========================================================================
    // 密码学与 WebAuthn 协议辅助方法
    // =========================================================================

    private static long validateAuthenticatorDataAndExtractSignCount(byte[] authData, String expectedRpId) {
        if (authData == null || authData.length < MIN_AUTH_DATA_LEN) {
            throw new BusinessException("A0403", "认证器数据长度不足（至少 37 字节），已拒绝处理");
        }
        byte[] actualRpHash = Arrays.copyOfRange(authData, 0, 32);
        byte[] expectedRpHash = sha256Bytes(expectedRpId.getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(expectedRpHash, actualRpHash)) {
            throw new BusinessException("A0403", "认证器 RP-ID 哈希校验不匹配，已拦截跨站凭据");
        }
        byte flags = authData[32];
        if ((flags & 0x01) == 0) {
            throw new BusinessException("A0403", "认证器未确认用户物理存在标志 (UP=0)，已拒绝核验");
        }
        return ((authData[33] & 0xFFL) << 24)
                | ((authData[34] & 0xFFL) << 16)
                | ((authData[35] & 0xFFL) << 8)
                | (authData[36] & 0xFFL);
    }

    private static PublicKey parseAndValidatePublicKey(byte[] spkiBytes, String normAlg) {
        try {
            X509EncodedKeySpec keySpec = new X509EncodedKeySpec(spkiBytes);
            if (ALG_ES256.equals(normAlg)) {
                PublicKey pub = KeyFactory.getInstance("EC").generatePublic(keySpec);
                if (!(pub instanceof ECPublicKey ecPub)) {
                    throw new BusinessException("A0400", "公钥类型与 ES256 算法不匹配");
                }
                int fieldBits = ecPub.getParams().getCurve().getField().getFieldSize();
                if (fieldBits != 256) {
                    throw new BusinessException("A0400", "ES256 仅支持 NIST P-256 椭圆曲线公钥");
                }
                return pub;
            }
            if (ALG_RS256.equals(normAlg)) {
                PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(keySpec);
                if (!(pub instanceof RSAPublicKey rsaPub)) {
                    throw new BusinessException("A0400", "公钥类型与 RS256 算法不匹配");
                }
                if (rsaPub.getModulus().bitLength() < 2048) {
                    throw new BusinessException("A0400", "RS256 公钥模长必须不少于 2048 位");
                }
                return pub;
            }
            throw new BusinessException("A0400", "不支持的通行密钥算法：" + normAlg);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0400", "无法解析通行密钥 SPKI 公钥格式，请检查编码后重试");
        }
    }

    private static boolean verifyCryptographicSignature(PublicKey publicKey, String normAlg,
                                                        byte[] payload, byte[] signatureBytes) {
        try {
            if (ALG_ES256.equals(normAlg)) {
                try {
                    Signature sig = Signature.getInstance("SHA256withECDSA");
                    sig.initVerify(publicKey);
                    sig.update(payload);
                    if (sig.verify(signatureBytes)) {
                        return true;
                    }
                } catch (Exception derEx) {
                    // 兼容部分客户端直接传入 64 字节 IEEE P1363 (r || s) 原始签名格式
                    if (signatureBytes.length == 64 && signatureBytes[0] != 0x30) {
                        Signature p1363 = Signature.getInstance("SHA256withECDSAinP1363Format");
                        p1363.initVerify(publicKey);
                        p1363.update(payload);
                        return p1363.verify(signatureBytes);
                    }
                    return false;
                }
                return false;
            }
            if (ALG_RS256.equals(normAlg)) {
                Signature sig = Signature.getInstance("SHA256withRSA");
                sig.initVerify(publicKey);
                sig.update(payload);
                return sig.verify(signatureBytes);
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private JsonNode parseJson(byte[] bytes, String fieldName) {
        try {
            return objectMapper.readTree(bytes);
        } catch (Exception e) {
            throw new BusinessException("A0400", fieldName + " JSON 格式解析失败");
        }
    }

    public static byte[] decodeBase64Flexible(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException("A0400", fieldName + " 不能为空");
        }
        String clean = raw.trim().replaceAll("\\s+", "");
        try {
            if (clean.indexOf('-') >= 0 || clean.indexOf('_') >= 0) {
                return Base64.getUrlDecoder().decode(clean);
            }
            return Base64.getDecoder().decode(clean);
        } catch (IllegalArgumentException e) {
            try {
                return Base64.getUrlDecoder().decode(clean);
            } catch (IllegalArgumentException e2) {
                throw new BusinessException("A0400", fieldName + " Base64 编码格式非法");
            }
        }
    }

    private static byte[] sha256Bytes(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(data);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String generateBase64UrlToken(int byteLen) {
        byte[] bytes = new byte[byteLen];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String normalizeAlgorithm(String raw) {
        if (raw == null || raw.isBlank()) {
            return ALG_ES256;
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "ES256", "-7", "ECDSA", "EC", "P-256" -> ALG_ES256;
            case "RS256", "-257", "RSA" -> ALG_RS256;
            default -> throw new BusinessException("A0400", "不支持的通行密钥签名算法：" + raw + "（仅支持 ES256 / RS256）");
        };
    }

    private static String normalizeActionCode(String actionCode) {
        if (actionCode == null || actionCode.isBlank()) {
            throw new BusinessException("A0400", "请指定二次身份核验对应的操作类型 (actionCode)");
        }
        String norm = actionCode.trim().toUpperCase(Locale.ROOT);
        if (!StepUpMfaService.VALID_ACTIONS.contains(norm)) {
            throw new BusinessException("A0400", "不支持的二次身份核验操作类型: " + norm);
        }
        return norm;
    }

    private static String normalizeRpId(String rpId, String fallbackOrigin) {
        if (StringUtils.hasText(rpId)) {
            return rpId.trim().toLowerCase(Locale.ROOT);
        }
        if (StringUtils.hasText(fallbackOrigin)) {
            try {
                String host = URI.create(fallbackOrigin.trim()).getHost();
                if (StringUtils.hasText(host)) {
                    return host.trim().toLowerCase(Locale.ROOT);
                }
            } catch (Exception ignored) {
            }
        }
        return "localhost";
    }

    private static String normalizeOrigin(String origin, String fallbackRpId) {
        if (StringUtils.hasText(origin)) {
            String trimmed = origin.trim();
            while (trimmed.endsWith("/")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            return trimmed;
        }
        String host = StringUtils.hasText(fallbackRpId) ? fallbackRpId.trim().toLowerCase(Locale.ROOT) : "localhost";
        return ("localhost".equals(host) || "127.0.0.1".equals(host)) ? "http://" + host : "https://" + host;
    }

    private static boolean originsMatch(String expected, String actual) {
        if (expected == null || actual == null) return false;
        String e = expected.trim();
        String a = actual.trim();
        while (e.endsWith("/")) e = e.substring(0, e.length() - 1);
        while (a.endsWith("/")) a = a.substring(0, a.length() - 1);
        return e.equalsIgnoreCase(a);
    }

    private static void assertAuthenticated(SysUser user) {
        if (user == null || !StringUtils.hasText(user.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
    }

    private static String challengeCacheKey(String tenantId, String username, String challenge) {
        return tenantId + ":" + username.toLowerCase(Locale.ROOT) + ":" + (challenge != null ? challenge.trim() : "");
    }

    private static String trimNullable(String value, int maxLen) {
        if (value == null) return null;
        String t = value.trim();
        if (t.isEmpty()) return null;
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            String safeOp = operator != null && operator.length() > 100 ? operator.substring(0, 100) : operator;
            auditChainService.appendAuditLog(0L, safeOp, "-- [PASSKEY] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("[Passkey] Append audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }

    private record RegistrationChallenge(String challenge, String rpId, String origin, long createdAtMs) {
    }

    private record AssertionChallenge(String challenge, String rpId, String origin,
                                      String actionCode, String targetRef, long createdAtMs) {
    }
}
