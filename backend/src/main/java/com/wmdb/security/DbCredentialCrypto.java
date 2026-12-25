package com.wmdb.security;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;

/**
 * 数据库实例凭证加密服务 (AES-256-GCM 随机 IV + 历史密文向后兼容解密)
 * <p>
 * 强制启动校验：非 dev/local/test 环境下必须通过环境变量配置强密钥，禁止静默降级或明文落库。
 * </p>
 */
@Slf4j
@Component
public class DbCredentialCrypto {

    public static final String GCM_PREFIX = "GCM:";
    private static final String LEGACY_SM4_PREFIX = "SM4:";
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private static final Set<String> KNOWN_WEAK_KEYS = Set.of(
            "1234567890123456",
            "1234567890abcdef1234567890abcdef",
            "PacerDefaultDevJwtSecretKeyMustBeAtLeast32BytesLong2026"
    );

    private final Environment environment;

    @Value("${wmdb.db.aes-key:}")
    private String rawAesKey;

    @Value("${wmdb.sm2.private-key:}")
    private String sm2PrivateKey;

    @Value("${wmdb.sm2.public-key:}")
    private String sm2PublicKey;

    @Value("${wmdb.security.allow-dev-defaults:false}")
    private boolean allowDevDefaults;

    private byte[] aes256KeyBytes;
    private String effectiveKeyString;

    @Autowired(required = false)
    private KmsKeyRing kmsKeyRing;

    public DbCredentialCrypto(Environment environment) {
        this.environment = environment;
    }

    /**
     * 供离线单元测试构造使用
     */
    public static DbCredentialCrypto forKey(String key) {
        DbCredentialCrypto instance = new DbCredentialCrypto(null);
        instance.rawAesKey = key;
        instance.allowDevDefaults = true;
        instance.initAndValidate();
        return instance;
    }

    public boolean isDevOrTestProfile() {
        if (allowDevDefaults) {
            return true;
        }
        if (environment == null) {
            return false;
        }
        for (String p : environment.getActiveProfiles()) {
            if ("dev".equalsIgnoreCase(p) || "local".equalsIgnoreCase(p) || "test".equalsIgnoreCase(p)) {
                return true;
            }
        }
        return false;
    }

    @PostConstruct
    public void initAndValidate() {
        boolean devOrTest = isDevOrTestProfile();
        String key = rawAesKey != null ? rawAesKey.trim() : "";

        if (key.isEmpty()) {
            if (devOrTest) {
                // 仅 dev/local/test 环境生成进程内临时随机密钥或使用测试配置密钥
                byte[] randomKey = new byte[32];
                SECURE_RANDOM.nextBytes(randomKey);
                this.aes256KeyBytes = randomKey;
                this.effectiveKeyString = Base64.getEncoder().encodeToString(randomKey);
                log.warn("[Security] WMDB_DB_AES_KEY not set in dev/test profile; using ephemeral in-memory key.");
            } else {
                throw new IllegalStateException("CRITICAL SECURITY VIOLATION: wmdb.db.aes-key (WMDB_DB_AES_KEY) must be configured in production!");
            }
        } else {
            if (!devOrTest && (key.length() < 16 || KNOWN_WEAK_KEYS.contains(key))) {
                throw new IllegalStateException("CRITICAL SECURITY VIOLATION: wmdb.db.aes-key is weak or uses a hardcoded default value!");
            }
            this.effectiveKeyString = key;
            this.aes256KeyBytes = deriveAes256Key(key);
        }

        // 配置并校验 SM2 密钥对
        if (sm2PrivateKey != null && !sm2PrivateKey.trim().isEmpty()
                && sm2PublicKey != null && !sm2PublicKey.trim().isEmpty()) {
            SmUtils.configureSm2(sm2PrivateKey.trim(), sm2PublicKey.trim());
        } else if (!devOrTest) {
            log.warn("[Security] Custom WMDB_SM2_PRIVATE_KEY/PUBLIC_KEY not provided; SM2 transport decryption disabled unless configured.");
            SmUtils.disableDefaultSm2ForProduction();
        }
    }

    public boolean isEncryptedFormat(String value) {
        if (value == null) return false;
        return value.startsWith(GCM_PREFIX) || value.startsWith(LEGACY_SM4_PREFIX);
    }

    /**
     * 使用 AES-256-GCM + 随机 12 字节 IV 加密数据库密码（失败直接抛错，严禁静默落明文）
     */
    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) {
            return "";
        }
        if (kmsKeyRing != null && kmsKeyRing.hasVersionedKey()) {
            return kmsKeyRing.encryptVersioned(plaintext);
        }
        if (aes256KeyBytes == null) {
            throw new IllegalStateException("Database credential encryption key is not initialized");
        }
        try {
            byte[] iv = new byte[GCM_IV_LEN];
            SECURE_RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aes256KeyBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return GCM_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encrypt database credential with AES-GCM", e);
        }
    }

    /**
     * 解密数据库凭证：优先解析新格式 AES-256-GCM，同时向后兼容历史 SM4 与 AES-ECB 密文
     */
    public String decrypt(String cipherText) {
        if (cipherText == null || cipherText.isEmpty()) {
            return "";
        }
        if (cipherText.startsWith(KmsKeyRing.VERSIONED_PREFIX) && kmsKeyRing != null) {
            return kmsKeyRing.decryptVersioned(cipherText);
        }
        if (cipherText.startsWith(GCM_PREFIX)) {
            if (aes256KeyBytes == null) {
                throw new IllegalStateException("Database credential encryption key is not initialized");
            }
            try {
                byte[] combined = Base64.getDecoder().decode(cipherText.substring(GCM_PREFIX.length()));
                if (combined.length <= GCM_IV_LEN) {
                    throw new IllegalArgumentException("Malformed AES-GCM ciphertext");
                }
                byte[] iv = Arrays.copyOfRange(combined, 0, GCM_IV_LEN);
                byte[] payload = Arrays.copyOfRange(combined, GCM_IV_LEN, combined.length);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aes256KeyBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
                byte[] plain = cipher.doFinal(payload);
                return new String(plain, StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to decrypt AES-GCM database credential", e);
            }
        }

        // 向后兼容历史 SM4 密文 (SM4:前缀 或 Hex)
        if (cipherText.startsWith(LEGACY_SM4_PREFIX)) {
            String payload = cipherText.substring(LEGACY_SM4_PREFIX.length());
            return SmUtils.sm4Decrypt(payload, effectiveKeyString);
        }
        if (cipherText.matches("^[0-9a-fA-F]{32,}$") && (cipherText.length() % 32 == 0)) {
            try {
                return SmUtils.sm4Decrypt(cipherText, effectiveKeyString);
            } catch (Exception ignored) {
                // Fall through to legacy AES-ECB attempt
            }
        }

        // 向后兼容历史 Base64 AES-ECB 密文
        try {
            byte[] decoded = Base64.getDecoder().decode(cipherText);
            if (decoded.length >= 16 && decoded.length % 16 == 0) {
                byte[] legacyKey = Arrays.copyOf(effectiveKeyString.getBytes(StandardCharsets.UTF_8), 16);
                Cipher c = Cipher.getInstance("AES/ECB/PKCS5Padding");
                c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(legacyKey, "AES"));
                return new String(c.doFinal(decoded), StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
        }

        throw new IllegalStateException("Unsupported or corrupted database credential ciphertext; please re-save instance password");
    }

    private static byte[] deriveAes256Key(String key) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return sha256.digest(key.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
