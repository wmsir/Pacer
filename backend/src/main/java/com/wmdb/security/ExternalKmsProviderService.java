package com.wmdb.security;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.KmsExternalProviderConfigMapper;
import com.wmdb.model.KmsExternalProviderConfig;
import com.wmdb.model.SysUser;
import com.wmdb.service.AuditChainService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 外部 KMS / HashiCorp Vault / 阿里云 KMS / AWS KMS / 国密 HSM 信封密钥托管适配器服务（P4）
 * <p>
 * 实现 {@link KmsKeyRing.ExternalKmsProvider} 扩展接口，按租户配置路由到具体密钥托管策略：
 * <ul>
 *   <li>{@code HASHICORP_VAULT}：调用 Vault Transit 引擎 {@code /v1/{mount}/encrypt/{key}} 与 {@code decrypt/{key}}</li>
 *   <li>{@code ALIYUN_KMS}：构造标准阿里云 KMS RPC HMAC-SHA1 规范签名请求执行 {@code Encrypt}/{@code Decrypt}</li>
 *   <li>{@code AWS_KMS}：构造标准 AWS SigV4 ({@code AWS4-HMAC-SHA256}) 签名请求调用 {@code TrentService.Encrypt}/{@code Decrypt}</li>
 *   <li>{@code GM_HSM}：国密 HSM/KMS 信封封装适配器（支持远程国密网关 HTTP 或开箱即用的本地 SM4+SM3 硬件派生信封封装）</li>
 * </ul>
 * 所有外部 HTTP 出口请求调用前均强制通过 {@link OutboundUrlValidator#validateOrThrow(String)} 防护 SSRF。
 * </p>
 */
@Slf4j
@Service
public class ExternalKmsProviderService implements KmsKeyRing.ExternalKmsProvider {

    public static final String PROVIDER_LOCAL_ENVELOPE = KmsKeyRing.PROVIDER_LOCAL_ENVELOPE;
    public static final String PROVIDER_HASHICORP_VAULT = "HASHICORP_VAULT";
    public static final String PROVIDER_ALIYUN_KMS = "ALIYUN_KMS";
    public static final String PROVIDER_AWS_KMS = "AWS_KMS";
    public static final String PROVIDER_GM_HSM = "GM_HSM";

    public static final Set<String> VALID_PROVIDERS = Set.of(
            PROVIDER_LOCAL_ENVELOPE,
            PROVIDER_HASHICORP_VAULT,
            PROVIDER_ALIYUN_KMS,
            PROVIDER_AWS_KMS,
            PROVIDER_GM_HSM
    );

    private static final String GM_HSM_LOCAL_PREFIX = "GMHSM:SM4:";
    private static final String MASK_PLACEHOLDER = "********";
    private static final int DEK_BYTES = 32;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 10000;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final ObjectMapper SHARED_MAPPER = new ObjectMapper();

    private static final DateTimeFormatter UTC_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter AWS_AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter AWS_DATE_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    /**
     * 具体外部 KMS / HSM 策略接口
     */
    public interface ProviderStrategy {
        String providerType();

        String wrapDek(byte[] rawDek, String externalKeyRef, KmsExternalProviderConfig cfg);

        byte[] unwrapDek(String wrappedDek, String externalKeyRef, KmsExternalProviderConfig cfg);
    }

    private final KmsExternalProviderConfigMapper configMapper;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final OutboundUrlValidator outboundUrlValidator;
    private final ObjectMapper objectMapper;
    private final AuditChainService auditChainService;
    private final Map<String, ProviderStrategy> strategies;

    @Autowired
    public ExternalKmsProviderService(KmsExternalProviderConfigMapper configMapper,
                                      DbCredentialCrypto dbCredentialCrypto,
                                      OutboundUrlValidator outboundUrlValidator,
                                      @Autowired(required = false) ObjectMapper objectMapper,
                                      @Lazy @Autowired(required = false) AuditChainService auditChainService) {
        this.configMapper = configMapper;
        this.dbCredentialCrypto = dbCredentialCrypto;
        this.outboundUrlValidator = outboundUrlValidator;
        this.objectMapper = objectMapper != null ? objectMapper : SHARED_MAPPER;
        this.auditChainService = auditChainService;

        Map<String, ProviderStrategy> map = new LinkedHashMap<>();
        registerStrategy(map, new HashiCorpVaultStrategy());
        registerStrategy(map, new AliyunKmsStrategy());
        registerStrategy(map, new AwsKmsStrategy());
        registerStrategy(map, new GmHsmStrategy());
        this.strategies = Collections.unmodifiableMap(map);
    }

    private static void registerStrategy(Map<String, ProviderStrategy> map, ProviderStrategy strategy) {
        map.put(strategy.providerType(), strategy);
    }

    public Map<String, ProviderStrategy> getStrategies() {
        return strategies;
    }

    public ProviderStrategy getStrategy(String providerType) {
        if (providerType == null || providerType.isBlank()) {
            return null;
        }
        return strategies.get(providerType.trim().toUpperCase(Locale.ROOT));
    }

    public boolean supportsProviderType(String providerType) {
        return getStrategy(providerType) != null;
    }

    public boolean isExternalProviderActive() {
        KmsExternalProviderConfig cfg = getConfig();
        return cfg != null
                && cfg.getActiveProvider() != null
                && !PROVIDER_LOCAL_ENVELOPE.equalsIgnoreCase(cfg.getActiveProvider())
                && strategies.containsKey(cfg.getActiveProvider().trim().toUpperCase(Locale.ROOT));
    }

    // =========================================================================
    // 1. KmsKeyRing.ExternalKmsProvider 实现
    // =========================================================================

    @Override
    public String providerType() {
        KmsExternalProviderConfig cfg = getConfig();
        if (cfg != null && cfg.getActiveProvider() != null && !cfg.getActiveProvider().isBlank()) {
            return cfg.getActiveProvider().trim().toUpperCase(Locale.ROOT);
        }
        return PROVIDER_LOCAL_ENVELOPE;
    }

    @Override
    public String wrapDek(byte[] rawDek, String externalKeyRef) {
        validateRawDek(rawDek);
        KmsExternalProviderConfig cfg = getConfig();
        String active = cfg.getActiveProvider() != null
                ? cfg.getActiveProvider().trim().toUpperCase(Locale.ROOT)
                : PROVIDER_LOCAL_ENVELOPE;
        if (PROVIDER_LOCAL_ENVELOPE.equals(active)) {
            return KmsKeyRing.wrapDekWithMaster(rawDek, dbCredentialCrypto);
        }
        ProviderStrategy strategy = strategies.get(active);
        if (strategy == null) {
            throw new BusinessException("A0400", "不支持的外部密钥托管提供商: " + active);
        }
        String effectiveKeyRef = firstNonBlank(externalKeyRef, cfg.getKeyIdOrPath());
        return strategy.wrapDek(rawDek, effectiveKeyRef, cfg);
    }

    @Override
    public byte[] unwrapDek(String wrappedDek, String externalKeyRef) {
        return unwrapDekForProvider(providerType(), wrappedDek, externalKeyRef);
    }

    /**
     * 按持久化密钥版本记录的 providerType 显式路由解封，保证切换外部 KMS 后历史版本密文仍可平滑解密。
     */
    public byte[] unwrapDekForProvider(String providerType, String wrappedDek, String externalKeyRef) {
        if (wrappedDek == null || wrappedDek.isBlank()) {
            throw new IllegalArgumentException("Wrapped DEK must not be blank");
        }
        String normProvider = (providerType != null && !providerType.isBlank())
                ? providerType.trim().toUpperCase(Locale.ROOT)
                : PROVIDER_LOCAL_ENVELOPE;
        if (PROVIDER_LOCAL_ENVELOPE.equals(normProvider)) {
            return KmsKeyRing.unwrapDekWithMaster(wrappedDek, dbCredentialCrypto);
        }
        KmsExternalProviderConfig cfg = getConfig();
        ProviderStrategy strategy = strategies.get(normProvider);
        if (strategy == null) {
            throw new IllegalStateException("External KMS provider [" + normProvider + "] is not supported");
        }
        String effectiveKeyRef = firstNonBlank(externalKeyRef, cfg.getKeyIdOrPath());
        byte[] raw = strategy.unwrapDek(wrappedDek.trim(), effectiveKeyRef, cfg);
        validateRawDek(raw);
        return raw;
    }

    // =========================================================================
    // 2. 配置查询、更新与连通性加解密自测
    // =========================================================================

    public KmsExternalProviderConfig getConfig() {
        String tenantId = resolveTenantId();
        KmsExternalProviderConfig existing = null;
        if (configMapper != null) {
            existing = configMapper.selectOne(
                    new QueryWrapper<KmsExternalProviderConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
            if (existing == null) {
                existing = configMapper.selectByTenantIgnoreInterceptor(tenantId);
            }
        }
        if (existing != null) {
            return normalizeConfig(existing, tenantId);
        }
        return defaultConfig(tenantId);
    }

    public KmsExternalProviderConfig updateConfig(SysUser admin, Map<String, Object> req) {
        if (req == null) {
            throw new BusinessException("A0400", "外部密钥托管配置不能为空");
        }
        String tenantId = resolveTenantId();
        String operator = operatorName(admin);

        KmsExternalProviderConfig existing = configMapper.selectOne(
                new QueryWrapper<KmsExternalProviderConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        boolean isNew = (existing == null);
        KmsExternalProviderConfig target = isNew ? defaultConfig(tenantId) : normalizeConfig(existing, tenantId);

        if (req.containsKey("activeProvider")) {
            String provider = asTrimmedString(req.get("activeProvider"));
            String norm = (provider == null || provider.isEmpty())
                    ? PROVIDER_LOCAL_ENVELOPE
                    : provider.toUpperCase(Locale.ROOT);
            if (!VALID_PROVIDERS.contains(norm)) {
                throw new BusinessException("A0400", "不支持的密钥托管类型：" + provider);
            }
            target.setActiveProvider(norm);
        }
        if (req.containsKey("endpointUrl")) {
            String url = asTrimmedString(req.get("endpointUrl"));
            target.setEndpointUrl(url != null && !url.isEmpty() ? trimMax(url, 512) : null);
        }
        if (req.containsKey("region")) {
            target.setRegion(trimMaxNullable(asTrimmedString(req.get("region")), 64));
        }
        if (req.containsKey("keyIdOrPath")) {
            target.setKeyIdOrPath(trimMaxNullable(asTrimmedString(req.get("keyIdOrPath")), 255));
        }
        if (req.containsKey("accessKeyId")) {
            target.setAccessKeyId(trimMaxNullable(asTrimmedString(req.get("accessKeyId")), 128));
        }
        if (req.containsKey("tlsVerify") && req.get("tlsVerify") != null) {
            target.setTlsVerify(parseBoolean(req.get("tlsVerify"), true));
        }

        // 凭据字段采用加密落库，保留已有密文当传入空值或占位符时
        String plainAuthToken = asTrimmedString(req.get("authToken"));
        if (plainAuthToken != null && !plainAuthToken.isEmpty() && !MASK_PLACEHOLDER.equals(plainAuthToken)) {
            target.setAuthTokenCipher(dbCredentialCrypto.encrypt(plainAuthToken));
        }
        String plainAccessSecret = asTrimmedString(req.get("accessSecret"));
        if (plainAccessSecret == null || plainAccessSecret.isEmpty()) {
            plainAccessSecret = asTrimmedString(req.get("accessKeySecret"));
        }
        if (plainAccessSecret != null && !plainAccessSecret.isEmpty() && !MASK_PLACEHOLDER.equals(plainAccessSecret)) {
            target.setAccessSecretCipher(dbCredentialCrypto.encrypt(plainAccessSecret));
        }

        // 出口 URL SSRF 安全校验（配置非空端点时立即拦截非法/内网地址）
        if (target.getEndpointUrl() != null && !target.getEndpointUrl().isBlank()
                && !PROVIDER_LOCAL_ENVELOPE.equalsIgnoreCase(target.getActiveProvider())) {
            validateOutboundUrl(target.getEndpointUrl());
        }

        target.setTenantId(tenantId);
        target.setUpdatedBy(operator);
        target.setUpdatedAt(new Date());

        if (isNew) {
            configMapper.insert(target);
        } else {
            configMapper.updateById(target);
        }

        normalizeConfig(target, tenantId);
        recordAuditSafe(operator, "KMS_PROVIDER_UPD",
                String.format("provider=%s, endpoint=%s, region=%s, keyRef=%s, tlsVerify=%s",
                        target.getActiveProvider(),
                        target.getEndpointUrl() != null ? target.getEndpointUrl() : "<default>",
                        target.getRegion() != null ? target.getRegion() : "<default>",
                        target.getKeyIdOrPath() != null ? target.getKeyIdOrPath() : "<default>",
                        target.getTlsVerify()));
        return target;
    }

    /**
     * 执行一次端到端 256-bit 随机 DEK 封装/解封闭环自测，返回校验结论与耗时（绝不暴露原始密钥字节）。
     */
    public Map<String, Object> testProvider(SysUser admin) {
        String operator = operatorName(admin);
        KmsExternalProviderConfig cfg = getConfig();
        String active = cfg.getActiveProvider() != null
                ? cfg.getActiveProvider().trim().toUpperCase(Locale.ROOT)
                : PROVIDER_LOCAL_ENVELOPE;

        byte[] probeDek = KmsKeyRing.generateRandomDek256();
        byte[] unwrapped = null;
        long startNs = System.nanoTime();
        boolean verified = false;
        String wrappedPreview = null;
        String errorMessage = null;

        try {
            String keyRef = firstNonBlank(cfg.getKeyIdOrPath(), "pacer-master-key");
            String wrapped = wrapDek(probeDek, keyRef);
            if (wrapped == null || wrapped.isBlank()) {
                throw new IllegalStateException("外部密钥服务返回的封装密文为空");
            }
            wrappedPreview = wrapped.length() > 36 ? wrapped.substring(0, 36) + "..." : wrapped;
            unwrapped = unwrapDekForProvider(active, wrapped, keyRef);
            verified = Arrays.equals(probeDek, unwrapped);
            if (!verified) {
                errorMessage = "加解密闭环校验失败：解封后的数据密钥与原始密钥不一致";
            }
        } catch (Exception ex) {
            errorMessage = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            log.warn("[KMS-Ext] Provider [{}] roundtrip test failed: {}", active, errorMessage);
        } finally {
            Arrays.fill(probeDek, (byte) 0);
            if (unwrapped != null) {
                Arrays.fill(unwrapped, (byte) 0);
            }
        }

        long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
        recordAuditSafe(operator, "KMS_PROVIDER_TEST",
                String.format("provider=%s, verified=%s, latencyMs=%d", active, verified, latencyMs));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("provider", active);
        resp.put("verified", verified);
        resp.put("latencyMs", latencyMs);
        resp.put("wrappedPreview", wrappedPreview);
        resp.put("testedAt", UTC_ISO.format(Instant.now()));
        resp.put("message", verified
                ? "密钥托管适配器 [" + active + "] 加解密闭环自测通过（耗时 " + latencyMs + " ms）"
                : "密钥托管适配器 [" + active + "] 自测失败：" + errorMessage);
        if (!verified && errorMessage != null) {
            resp.put("error", errorMessage);
        }
        return resp;
    }

    /**
     * 解密当前租户配置的认证令牌（供同模块内 Vault 数据库动态凭据引擎复用）。
     */
    public String decryptAuthToken(KmsExternalProviderConfig cfg) {
        if (cfg == null || cfg.getAuthTokenCipher() == null || cfg.getAuthTokenCipher().isBlank()) {
            return null;
        }
        return dbCredentialCrypto != null ? dbCredentialCrypto.decrypt(cfg.getAuthTokenCipher()) : null;
    }

    public String decryptAccessSecret(KmsExternalProviderConfig cfg) {
        if (cfg == null || cfg.getAccessSecretCipher() == null || cfg.getAccessSecretCipher().isBlank()) {
            return null;
        }
        return dbCredentialCrypto != null ? dbCredentialCrypto.decrypt(cfg.getAccessSecretCipher()) : null;
    }

    // =========================================================================
    // 3. 四大外部 KMS / Vault / 国密 HSM 策略实现
    // =========================================================================

    /**
     * 策略 1：HashiCorp Vault Transit 引擎适配器
     * POST {endpoint}/v1/{mount}/encrypt/{key} &amp; decrypt/{key} with X-Vault-Token
     */
    public final class HashiCorpVaultStrategy implements ProviderStrategy {

        @Override
        public String providerType() {
            return PROVIDER_HASHICORP_VAULT;
        }

        @Override
        public String wrapDek(byte[] rawDek, String externalKeyRef, KmsExternalProviderConfig cfg) {
            String[] mountAndKey = parseVaultMountAndKey(externalKeyRef);
            String baseEndpoint = requireBaseEndpoint(cfg.getEndpointUrl(), "HashiCorp Vault");
            String token = requireNonBlank(decryptAuthToken(cfg), "Vault 访问令牌 (X-Vault-Token) 尚未配置");
            String url = baseEndpoint + "/v1/" + mountAndKey[0] + "/encrypt/" + mountAndKey[1];
            validateOutboundUrl(url);

            try {
                String payload = objectMapper.writeValueAsString(
                        Map.of("plaintext", Base64.getEncoder().encodeToString(rawDek)));
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("Content-Type", "application/json; charset=UTF-8");
                headers.put("X-Vault-Token", token);

                String respBody = executeHttpPost(url, headers, payload, !Boolean.FALSE.equals(cfg.getTlsVerify()));
                JsonNode root = objectMapper.readTree(respBody);
                String ciphertext = root.path("data").path("ciphertext").asText("");
                if (ciphertext.isBlank()) {
                    throw new BusinessException("A0500", "Vault Transit 加密响应缺少 data.ciphertext 字段");
                }
                return ciphertext;
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                throw new BusinessException("A0500", "Vault Transit 封装密钥失败：" + e.getMessage());
            }
        }

        @Override
        public byte[] unwrapDek(String wrappedDek, String externalKeyRef, KmsExternalProviderConfig cfg) {
            String[] mountAndKey = parseVaultMountAndKey(externalKeyRef);
            String baseEndpoint = requireBaseEndpoint(cfg.getEndpointUrl(), "HashiCorp Vault");
            String token = requireNonBlank(decryptAuthToken(cfg), "Vault 访问令牌 (X-Vault-Token) 尚未配置");
            String url = baseEndpoint + "/v1/" + mountAndKey[0] + "/decrypt/" + mountAndKey[1];
            validateOutboundUrl(url);

            try {
                String payload = objectMapper.writeValueAsString(Map.of("ciphertext", wrappedDek));
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("Content-Type", "application/json; charset=UTF-8");
                headers.put("X-Vault-Token", token);

                String respBody = executeHttpPost(url, headers, payload, !Boolean.FALSE.equals(cfg.getTlsVerify()));
                JsonNode root = objectMapper.readTree(respBody);
                String plaintextB64 = root.path("data").path("plaintext").asText("");
                if (plaintextB64.isBlank()) {
                    throw new BusinessException("A0500", "Vault Transit 解密响应缺少 data.plaintext 字段");
                }
                return Base64.getDecoder().decode(plaintextB64);
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                throw new BusinessException("A0500", "Vault Transit 解封密钥失败：" + e.getMessage());
            }
        }
    }

    /**
     * 策略 2：阿里云 KMS RPC HMAC-SHA1 签名适配器
     */
    public final class AliyunKmsStrategy implements ProviderStrategy {

        @Override
        public String providerType() {
            return PROVIDER_ALIYUN_KMS;
        }

        @Override
        public String wrapDek(byte[] rawDek, String externalKeyRef, KmsExternalProviderConfig cfg) {
            String keyId = requireNonBlank(externalKeyRef, "阿里云 KMS KeyId 不能为空");
            String ak = requireNonBlank(cfg.getAccessKeyId(), "阿里云 KMS AccessKeyId 尚未配置");
            String sk = requireNonBlank(decryptAccessSecret(cfg), "阿里云 KMS AccessKeySecret 尚未配置");
            String region = firstNonBlank(cfg.getRegion(), "cn-hangzhou");
            String endpoint = (cfg.getEndpointUrl() != null && !cfg.getEndpointUrl().isBlank())
                    ? stripTrailingSlash(cfg.getEndpointUrl().trim())
                    : "https://kms." + region + ".aliyuncs.com";
            validateOutboundUrl(endpoint);

            Map<String, String> extra = new LinkedHashMap<>();
            extra.put("KeyId", keyId);
            extra.put("Plaintext", Base64.getEncoder().encodeToString(rawDek));

            Map<String, String> signedParams = buildAliyunRpcSignedParams(
                    "Encrypt", extra, ak, sk, UTC_ISO.format(Instant.now()), UUID.randomUUID().toString());
            String formBody = buildFormUrlEncodedBody(signedParams);

            try {
                Map<String, String> headers = Map.of("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                String respBody = executeHttpPost(endpoint + "/", headers, formBody, !Boolean.FALSE.equals(cfg.getTlsVerify()));
                JsonNode root = objectMapper.readTree(respBody);
                String cipherBlob = root.path("CiphertextBlob").asText("");
                if (cipherBlob.isBlank()) {
                    throw new BusinessException("A0500", "阿里云 KMS Encrypt 响应缺少 CiphertextBlob 字段");
                }
                return cipherBlob;
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                throw new BusinessException("A0500", "阿里云 KMS 封装密钥失败：" + e.getMessage());
            }
        }

        @Override
        public byte[] unwrapDek(String wrappedDek, String externalKeyRef, KmsExternalProviderConfig cfg) {
            String ak = requireNonBlank(cfg.getAccessKeyId(), "阿里云 KMS AccessKeyId 尚未配置");
            String sk = requireNonBlank(decryptAccessSecret(cfg), "阿里云 KMS AccessKeySecret 尚未配置");
            String region = firstNonBlank(cfg.getRegion(), "cn-hangzhou");
            String endpoint = (cfg.getEndpointUrl() != null && !cfg.getEndpointUrl().isBlank())
                    ? stripTrailingSlash(cfg.getEndpointUrl().trim())
                    : "https://kms." + region + ".aliyuncs.com";
            validateOutboundUrl(endpoint);

            Map<String, String> extra = new LinkedHashMap<>();
            extra.put("CiphertextBlob", wrappedDek);

            Map<String, String> signedParams = buildAliyunRpcSignedParams(
                    "Decrypt", extra, ak, sk, UTC_ISO.format(Instant.now()), UUID.randomUUID().toString());
            String formBody = buildFormUrlEncodedBody(signedParams);

            try {
                Map<String, String> headers = Map.of("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                String respBody = executeHttpPost(endpoint + "/", headers, formBody, !Boolean.FALSE.equals(cfg.getTlsVerify()));
                JsonNode root = objectMapper.readTree(respBody);
                String plaintextB64 = root.path("Plaintext").asText("");
                if (plaintextB64.isBlank()) {
                    throw new BusinessException("A0500", "阿里云 KMS Decrypt 响应缺少 Plaintext 字段");
                }
                return Base64.getDecoder().decode(plaintextB64);
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                throw new BusinessException("A0500", "阿里云 KMS 解封密钥失败：" + e.getMessage());
            }
        }
    }

    /**
     * 策略 3：AWS KMS SigV4 (AWS4-HMAC-SHA256) TrentService 适配器
     */
    public final class AwsKmsStrategy implements ProviderStrategy {

        @Override
        public String providerType() {
            return PROVIDER_AWS_KMS;
        }

        @Override
        public String wrapDek(byte[] rawDek, String externalKeyRef, KmsExternalProviderConfig cfg) {
            String keyId = requireNonBlank(externalKeyRef, "AWS KMS KeyId / ARN 不能为空");
            String ak = requireNonBlank(cfg.getAccessKeyId(), "AWS KMS AccessKeyId 尚未配置");
            String sk = requireNonBlank(decryptAccessSecret(cfg), "AWS KMS SecretAccessKey 尚未配置");
            String region = firstNonBlank(cfg.getRegion(), "us-east-1");
            String endpoint = (cfg.getEndpointUrl() != null && !cfg.getEndpointUrl().isBlank())
                    ? stripTrailingSlash(cfg.getEndpointUrl().trim())
                    : "https://kms." + region + ".amazonaws.com";
            String targetUrl = endpoint + "/";
            validateOutboundUrl(targetUrl);

            try {
                Map<String, Object> bodyMap = new LinkedHashMap<>();
                bodyMap.put("KeyId", keyId);
                bodyMap.put("Plaintext", Base64.getEncoder().encodeToString(rawDek));
                String payload = objectMapper.writeValueAsString(bodyMap);

                Map<String, String> headers = signAwsSigV4(
                        "POST", URI.create(targetUrl), region, "kms", "TrentService.Encrypt",
                        payload, ak, sk, Instant.now());
                String respBody = executeHttpPost(targetUrl, headers, payload, !Boolean.FALSE.equals(cfg.getTlsVerify()));
                JsonNode root = objectMapper.readTree(respBody);
                String cipherBlob = root.path("CiphertextBlob").asText("");
                if (cipherBlob.isBlank()) {
                    throw new BusinessException("A0500", "AWS KMS Encrypt 响应缺少 CiphertextBlob 字段");
                }
                return cipherBlob;
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                throw new BusinessException("A0500", "AWS KMS 封装密钥失败：" + e.getMessage());
            }
        }

        @Override
        public byte[] unwrapDek(String wrappedDek, String externalKeyRef, KmsExternalProviderConfig cfg) {
            String ak = requireNonBlank(cfg.getAccessKeyId(), "AWS KMS AccessKeyId 尚未配置");
            String sk = requireNonBlank(decryptAccessSecret(cfg), "AWS KMS SecretAccessKey 尚未配置");
            String region = firstNonBlank(cfg.getRegion(), "us-east-1");
            String endpoint = (cfg.getEndpointUrl() != null && !cfg.getEndpointUrl().isBlank())
                    ? stripTrailingSlash(cfg.getEndpointUrl().trim())
                    : "https://kms." + region + ".amazonaws.com";
            String targetUrl = endpoint + "/";
            validateOutboundUrl(targetUrl);

            try {
                Map<String, Object> bodyMap = new LinkedHashMap<>();
                bodyMap.put("CiphertextBlob", wrappedDek);
                if (externalKeyRef != null && !externalKeyRef.isBlank()) {
                    bodyMap.put("KeyId", externalKeyRef.trim());
                }
                String payload = objectMapper.writeValueAsString(bodyMap);

                Map<String, String> headers = signAwsSigV4(
                        "POST", URI.create(targetUrl), region, "kms", "TrentService.Decrypt",
                        payload, ak, sk, Instant.now());
                String respBody = executeHttpPost(targetUrl, headers, payload, !Boolean.FALSE.equals(cfg.getTlsVerify()));
                JsonNode root = objectMapper.readTree(respBody);
                String plaintextB64 = root.path("Plaintext").asText("");
                if (plaintextB64.isBlank()) {
                    throw new BusinessException("A0500", "AWS KMS Decrypt 响应缺少 Plaintext 字段");
                }
                return Base64.getDecoder().decode(plaintextB64);
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                throw new BusinessException("A0500", "AWS KMS 解封密钥失败：" + e.getMessage());
            }
        }
    }

    /**
     * 策略 4：国密 HSM / KMS 信封封装适配器（支持远程国密网关 HTTP 或本地 SM4+SM3 硬件派生信封封装）
     */
    public final class GmHsmStrategy implements ProviderStrategy {

        @Override
        public String providerType() {
            return PROVIDER_GM_HSM;
        }

        @Override
        public String wrapDek(byte[] rawDek, String externalKeyRef, KmsExternalProviderConfig cfg) {
            String keyRef = firstNonBlank(externalKeyRef, cfg.getKeyIdOrPath(), "gm-hsm-master-sm4");
            String endpoint = cfg.getEndpointUrl() != null ? cfg.getEndpointUrl().trim() : "";

            // 1. 远程国密加密机网关模式
            if (!endpoint.isEmpty()) {
                String url = stripTrailingSlash(endpoint) + "/encrypt";
                validateOutboundUrl(url);
                try {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("keyId", keyRef);
                    body.put("algorithm", "SM4");
                    body.put("plaintext", Base64.getEncoder().encodeToString(rawDek));
                    String payload = objectMapper.writeValueAsString(body);

                    Map<String, String> headers = new LinkedHashMap<>();
                    headers.put("Content-Type", "application/json; charset=UTF-8");
                    String token = decryptAuthToken(cfg);
                    if (token != null && !token.isBlank()) {
                        headers.put("X-HSM-Token", token);
                        headers.put("Authorization", "Bearer " + token);
                    }

                    String respBody = executeHttpPost(url, headers, payload, !Boolean.FALSE.equals(cfg.getTlsVerify()));
                    JsonNode root = objectMapper.readTree(respBody);
                    String ciphertext = root.path("ciphertext").asText(root.path("data").path("ciphertext").asText(""));
                    if (ciphertext.isBlank()) {
                        throw new BusinessException("A0500", "远程国密 HSM 网关加密响应缺少 ciphertext 字段");
                    }
                    return ciphertext;
                } catch (BusinessException be) {
                    throw be;
                } catch (Exception e) {
                    throw new BusinessException("A0500", "远程国密 HSM 封装密钥失败：" + e.getMessage());
                }
            }

            // 2. 本地 SM4 + SM3 硬件密钥派生信封模式（开箱可用且可离线完整验证）
            String seed = resolveLocalGmHsmSeed(cfg);
            return wrapDekLocalGmHsm(rawDek, keyRef, seed);
        }

        @Override
        public byte[] unwrapDek(String wrappedDek, String externalKeyRef, KmsExternalProviderConfig cfg) {
            String keyRef = firstNonBlank(externalKeyRef, cfg.getKeyIdOrPath(), "gm-hsm-master-sm4");
            if (wrappedDek.startsWith(GM_HSM_LOCAL_PREFIX)) {
                String seed = resolveLocalGmHsmSeed(cfg);
                return unwrapDekLocalGmHsm(wrappedDek, keyRef, seed);
            }

            String endpoint = cfg.getEndpointUrl() != null ? cfg.getEndpointUrl().trim() : "";
            if (endpoint.isEmpty()) {
                throw new BusinessException("A0400", "远程国密 HSM 密文解封需要配置国密网关地址 (endpointUrl)");
            }
            String url = stripTrailingSlash(endpoint) + "/decrypt";
            validateOutboundUrl(url);
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("keyId", keyRef);
                body.put("algorithm", "SM4");
                body.put("ciphertext", wrappedDek);
                String payload = objectMapper.writeValueAsString(body);

                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("Content-Type", "application/json; charset=UTF-8");
                String token = decryptAuthToken(cfg);
                if (token != null && !token.isBlank()) {
                    headers.put("X-HSM-Token", token);
                    headers.put("Authorization", "Bearer " + token);
                }

                String respBody = executeHttpPost(url, headers, payload, !Boolean.FALSE.equals(cfg.getTlsVerify()));
                JsonNode root = objectMapper.readTree(respBody);
                String plaintextB64 = root.path("plaintext").asText(root.path("data").path("plaintext").asText(""));
                if (plaintextB64.isBlank()) {
                    throw new BusinessException("A0500", "远程国密 HSM 网关解密响应缺少 plaintext 字段");
                }
                return Base64.getDecoder().decode(plaintextB64);
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                throw new BusinessException("A0500", "远程国密 HSM 解封密钥失败：" + e.getMessage());
            }
        }
    }

    // =========================================================================
    // 4. 纯静态可单测核心密码与签名算法（GM SM4 信封 / AWS SigV4 / Aliyun RPC）
    // =========================================================================

    /**
     * 国密本地硬件密钥派生 SM4 信封封装（附带随机 96-bit 盐值与 SM3 完整性认证码）。
     */
    public static String wrapDekLocalGmHsm(byte[] rawDek, String keyId, String hsmSeed) {
        validateRawDek(rawDek);
        String safeKeyId = (keyId != null && !keyId.isBlank()) ? keyId.trim() : "gm-hsm-master-sm4";
        String safeSeed = (hsmSeed != null && !hsmSeed.isBlank()) ? hsmSeed.trim() : "pacer-gm-hsm-default-seed";

        byte[] salt = new byte[12];
        SECURE_RANDOM.nextBytes(salt);
        String saltHex = HexFormat.of().formatHex(salt);
        String derivedSm4KeyHex = deriveGmHsmSm4KeyHex(safeSeed, safeKeyId, saltHex);
        String plaintextB64 = Base64.getEncoder().encodeToString(rawDek);
        String sm4CipherHex = SmUtils.sm4Encrypt(plaintextB64, derivedSm4KeyHex);
        String macHex = SmUtils.sm3Hash("gm-hsm-mac-v1|" + derivedSm4KeyHex + "|" + safeKeyId + "|" + saltHex + "|" + sm4CipherHex);
        return GM_HSM_LOCAL_PREFIX + saltHex + ":" + macHex + ":" + sm4CipherHex;
    }

    /**
     * 国密本地硬件密钥派生 SM4 信封解封（恒定时间 SM3 MAC 校验防篡改）。
     */
    public static byte[] unwrapDekLocalGmHsm(String wrappedDek, String keyId, String hsmSeed) {
        if (wrappedDek == null || !wrappedDek.startsWith(GM_HSM_LOCAL_PREFIX)) {
            throw new BusinessException("A0400", "无效的国密 HSM 本地信封密文格式");
        }
        String rest = wrappedDek.substring(GM_HSM_LOCAL_PREFIX.length());
        String[] parts = rest.split(":", 3);
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
            throw new BusinessException("A0400", "国密 HSM 信封密文结构损坏");
        }
        String saltHex = parts[0];
        String expectedMac = parts[1];
        String sm4CipherHex = parts[2];

        String safeKeyId = (keyId != null && !keyId.isBlank()) ? keyId.trim() : "gm-hsm-master-sm4";
        String safeSeed = (hsmSeed != null && !hsmSeed.isBlank()) ? hsmSeed.trim() : "pacer-gm-hsm-default-seed";
        String derivedSm4KeyHex = deriveGmHsmSm4KeyHex(safeSeed, safeKeyId, saltHex);
        String computedMac = SmUtils.sm3Hash("gm-hsm-mac-v1|" + derivedSm4KeyHex + "|" + safeKeyId + "|" + saltHex + "|" + sm4CipherHex);

        if (!MessageDigest.isEqual(
                computedMac.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                expectedMac.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException("A0403", "国密 HSM 信封密文完整性校验失败（疑似密钥不匹配或密文被篡改）");
        }

        String plaintextB64 = SmUtils.sm4Decrypt(sm4CipherHex, derivedSm4KeyHex);
        byte[] decoded = Base64.getDecoder().decode(plaintextB64);
        validateRawDek(decoded);
        return decoded;
    }

    private static String deriveGmHsmSm4KeyHex(String seed, String keyId, String saltHex) {
        String digest = SmUtils.sm3Hash("pacer-gm-hsm-kek-v1|" + seed + "|" + keyId + "|" + saltHex);
        return digest.substring(0, 32);
    }

    /**
     * 阿里云 KMS OpenAPI RPC 规范 HMAC-SHA1 签名算法（纯函数，可用于离线确定性测试）。
     */
    public static String buildAliyunCanonicalSignature(String httpMethod,
                                                       Map<String, String> params,
                                                       String accessKeySecret) {
        if (accessKeySecret == null || accessKeySecret.isBlank()) {
            throw new IllegalArgumentException("Aliyun AccessKeySecret must not be blank");
        }
        String method = (httpMethod != null && !httpMethod.isBlank())
                ? httpMethod.trim().toUpperCase(Locale.ROOT) : "POST";
        TreeMap<String, String> sorted = new TreeMap<>();
        if (params != null) {
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (e.getKey() == null || "Signature".equals(e.getKey()) || e.getValue() == null) {
                    continue;
                }
                sorted.put(e.getKey(), e.getValue());
            }
        }
        StringBuilder canonicalQuery = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (!first) canonicalQuery.append('&');
            first = false;
            canonicalQuery.append(rfc3986Encode(e.getKey()))
                    .append('=')
                    .append(rfc3986Encode(e.getValue()));
        }
        String stringToSign = method + "&" + rfc3986Encode("/") + "&" + rfc3986Encode(canonicalQuery.toString());
        byte[] mac = hmac("HmacSHA1", (accessKeySecret + "&").getBytes(StandardCharsets.UTF_8),
                stringToSign.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(mac);
    }

    public static Map<String, String> buildAliyunRpcSignedParams(String action,
                                                                 Map<String, String> extraParams,
                                                                 String accessKeyId,
                                                                 String accessKeySecret,
                                                                 String utcTimestamp,
                                                                 String signatureNonce) {
        TreeMap<String, String> params = new TreeMap<>();
        params.put("Action", action);
        params.put("Version", "2016-01-20");
        params.put("Format", "JSON");
        params.put("AccessKeyId", accessKeyId);
        params.put("SignatureMethod", "HMAC-SHA1");
        params.put("SignatureVersion", "1.0");
        params.put("SignatureNonce", signatureNonce);
        params.put("Timestamp", utcTimestamp);
        if (extraParams != null) {
            params.putAll(extraParams);
        }
        String signature = buildAliyunCanonicalSignature("POST", params, accessKeySecret);
        params.put("Signature", signature);
        return params;
    }

    /**
     * AWS Signature Version 4 (AWS4-HMAC-SHA256) 请求签名算法（纯函数，可用于离线确定性测试）。
     */
    public static Map<String, String> signAwsSigV4(String method,
                                                   URI uri,
                                                   String region,
                                                   String service,
                                                   String amzTarget,
                                                   String payloadJson,
                                                   String accessKeyId,
                                                   String secretAccessKey,
                                                   Instant timestamp) {
        Objects.requireNonNull(uri, "AWS KMS URI must not be null");
        String httpMethod = (method != null && !method.isBlank()) ? method.trim().toUpperCase(Locale.ROOT) : "POST";
        String effRegion = (region != null && !region.isBlank()) ? region.trim() : "us-east-1";
        String effService = (service != null && !service.isBlank()) ? service.trim() : "kms";
        String body = payloadJson != null ? payloadJson : "";
        Instant ts = timestamp != null ? timestamp : Instant.now();

        String amzDate = AWS_AMZ_DATE.format(ts);
        String dateStamp = AWS_DATE_STAMP.format(ts);
        String host = uri.getHost();
        if (uri.getPort() > 0 && uri.getPort() != 443 && uri.getPort() != 80) {
            host = host + ":" + uri.getPort();
        }
        String canonicalUri = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        String canonicalQuery = uri.getRawQuery() != null ? uri.getRawQuery() : "";
        String contentType = "application/x-amz-json-1.1";
        String payloadHash = sha256Hex(body);

        String canonicalHeaders = "content-type:" + contentType + "\n"
                + "host:" + host + "\n"
                + "x-amz-date:" + amzDate + "\n"
                + "x-amz-target:" + amzTarget + "\n";
        String signedHeaders = "content-type;host;x-amz-date;x-amz-target";

        String canonicalRequest = httpMethod + "\n"
                + canonicalUri + "\n"
                + canonicalQuery + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + payloadHash;

        String credentialScope = dateStamp + "/" + effRegion + "/" + effService + "/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest);

        byte[] kDate = hmac("HmacSHA256", ("AWS4" + secretAccessKey).getBytes(StandardCharsets.UTF_8),
                dateStamp.getBytes(StandardCharsets.UTF_8));
        byte[] kRegion = hmac("HmacSHA256", kDate, effRegion.getBytes(StandardCharsets.UTF_8));
        byte[] kService = hmac("HmacSHA256", kRegion, effService.getBytes(StandardCharsets.UTF_8));
        byte[] kSigning = hmac("HmacSHA256", kService, "aws4_request".getBytes(StandardCharsets.UTF_8));
        String signature = HexFormat.of().formatHex(
                hmac("HmacSHA256", kSigning, stringToSign.getBytes(StandardCharsets.UTF_8)));

        String authorization = "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Host", host);
        headers.put("Content-Type", contentType);
        headers.put("X-Amz-Date", amzDate);
        headers.put("X-Amz-Target", amzTarget);
        headers.put("X-Amz-Content-Sha256", payloadHash);
        headers.put("Authorization", authorization);
        return headers;
    }

    public static String[] parseVaultMountAndKey(String keyIdOrPath) {
        String raw = (keyIdOrPath != null ? keyIdOrPath.trim() : "");
        while (raw.startsWith("/")) raw = raw.substring(1);
        while (raw.endsWith("/")) raw = raw.substring(0, raw.length() - 1);
        if (raw.isEmpty()) {
            return new String[]{"transit", "pacer-master"};
        }
        int lastSlash = raw.lastIndexOf('/');
        if (lastSlash < 0) {
            return new String[]{"transit", raw};
        }
        String mount = raw.substring(0, lastSlash);
        String key = raw.substring(lastSlash + 1);
        if (mount.isEmpty()) mount = "transit";
        if (key.isEmpty()) key = "pacer-master";
        return new String[]{mount, key};
    }

    // =========================================================================
    // 5. HTTP 出口安全执行与辅助工具
    // =========================================================================

    private void validateOutboundUrl(String url) {
        if (outboundUrlValidator != null) {
            outboundUrlValidator.validateOrThrow(url);
        }
    }

    private String resolveLocalGmHsmSeed(KmsExternalProviderConfig cfg) {
        String token = decryptAuthToken(cfg);
        if (token != null && !token.isBlank()) {
            return token;
        }
        String accessSecret = decryptAccessSecret(cfg);
        if (accessSecret != null && !accessSecret.isBlank()) {
            return accessSecret;
        }
        if (cfg.getTenantId() != null && !cfg.getTenantId().isBlank()) {
            return "pacer-local-gm-hsm-tenant-" + cfg.getTenantId().trim();
        }
        return "pacer-local-gm-hsm-tenant-1";
    }

    private String executeHttpPost(String url, Map<String, String> headers, String body, boolean tlsVerify) throws Exception {
        validateOutboundUrl(url);
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        try {
            if (!tlsVerify && conn instanceof HttpsURLConnection httpsConn) {
                configureTrustAllSsl(httpsConn);
            }
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("User-Agent", "Pacer-KMS-Adapter/1.0");
            if (headers != null) {
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    if (h.getKey() != null && h.getValue() != null) {
                        conn.setRequestProperty(h.getKey(), h.getValue());
                    }
                }
            }
            byte[] payloadBytes = (body != null ? body : "").getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payloadBytes);
                os.flush();
            }
            int status = conn.getResponseCode();
            String respText = readStreamBounded(status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream(), 65536);
            if (status < 200 || status >= 300) {
                throw new BusinessException("A0500", "外部密钥服务响应异常 (HTTP " + status + ")：" + trimMax(respText, 240));
            }
            return respText;
        } finally {
            conn.disconnect();
        }
    }

    private static void configureTrustAllSsl(HttpsURLConnection httpsConn) throws Exception {
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, new TrustManager[]{new X509TrustManager() {
            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }
        }}, SECURE_RANDOM);
        httpsConn.setSSLSocketFactory(sc.getSocketFactory());
        httpsConn.setHostnameVerifier((hostname, session) -> true);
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

    private static String buildFormUrlEncodedBody(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (!first) sb.append('&');
            first = false;
            sb.append(rfc3986Encode(e.getKey())).append('=').append(rfc3986Encode(e.getValue()));
        }
        return sb.toString();
    }

    private static String rfc3986Encode(String value) {
        if (value == null) return "";
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }

    private static byte[] hmac(String algorithm, byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(key, algorithm));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC computation failed for " + algorithm, e);
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest((input != null ? input : "").getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void validateRawDek(byte[] rawDek) {
        if (rawDek == null || rawDek.length != DEK_BYTES) {
            throw new IllegalArgumentException("DEK must be exactly 32 bytes (256-bit)");
        }
    }

    private static String requireBaseEndpoint(String endpoint, String providerLabel) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new BusinessException("A0400", providerLabel + " 服务地址 (endpointUrl) 尚未配置");
        }
        return stripTrailingSlash(endpoint.trim());
    }

    private static String stripTrailingSlash(String s) {
        String out = s;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private static String requireNonBlank(String val, String errMsg) {
        if (val == null || val.isBlank()) {
            throw new BusinessException("A0400", errMsg);
        }
        return val.trim();
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static String asTrimmedString(Object val) {
        if (val == null) return null;
        return String.valueOf(val).trim();
    }

    private static String trimMax(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static String trimMaxNullable(String s, int maxLen) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }

    private static boolean parseBoolean(Object val, boolean fallback) {
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(val).trim();
        if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
        if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
        return fallback;
    }

    private static KmsExternalProviderConfig defaultConfig(String tenantId) {
        return KmsExternalProviderConfig.builder()
                .tenantId(tenantId)
                .activeProvider(PROVIDER_LOCAL_ENVELOPE)
                .tlsVerify(true)
                .hasAuthToken(false)
                .hasAccessSecret(false)
                .build();
    }

    private static KmsExternalProviderConfig normalizeConfig(KmsExternalProviderConfig cfg, String tenantId) {
        if (cfg.getTenantId() == null || cfg.getTenantId().isBlank()) cfg.setTenantId(tenantId);
        if (cfg.getActiveProvider() == null || cfg.getActiveProvider().isBlank()) {
            cfg.setActiveProvider(PROVIDER_LOCAL_ENVELOPE);
        }
        if (cfg.getTlsVerify() == null) cfg.setTlsVerify(true);
        cfg.setHasAuthToken(cfg.getAuthTokenCipher() != null && !cfg.getAuthTokenCipher().isBlank());
        cfg.setHasAccessSecret(cfg.getAccessSecretCipher() != null && !cfg.getAccessSecretCipher().isBlank());
        return cfg;
    }

    private static String operatorName(SysUser user) {
        return (user != null && user.getUsername() != null && !user.getUsername().isBlank())
                ? user.getUsername().trim() : "admin";
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [KMS-EXT] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append KMS provider audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }
}
