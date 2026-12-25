package com.wmdb.security;

import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KMS 版本化信封密钥环（AES-256-GCM）
 * <p>
 * 1. 新密文统一采用 {@code GCM:v{version}:<base64(12B-iv + ciphertext)>} 格式（{@code version >= 1}）；
 * 2. 密钥环内存维护多版本数据密钥 (DEK)，支持零停机在线密钥轮换：写入使用激活版本，解密自动按密文前缀定位对应版本；
 * 3. 向后无缝兼容历史 {@code GCM:<base64>}（视为 v0）、SM4 与旧版密文，自动委托给底层主密钥加解密器；
 * 4. 所有 DEK 落库前均由主密钥 (KEK) 或外部 KMS 封装，禁止明文存储原始 DEK。
 * </p>
 */
@Component
public class KmsKeyRing {

    public static final String VERSIONED_PREFIX = "GCM:v";
    public static final String LEGACY_GCM_PREFIX = "GCM:";
    public static final String PROVIDER_LOCAL_ENVELOPE = "LOCAL_ENVELOPE";

    private static final int DEK_BYTES = 32;
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Pattern VERSIONED_CIPHER_PATTERN = Pattern.compile("^GCM:v([1-9]\\d*):(.+)$", Pattern.DOTALL);

    /**
     * 外部 KMS / HSM 密钥封装扩展接口（便于对接云 KMS 或自建 Vault 密钥托管服务）
     */
    public interface ExternalKmsProvider {
        String providerType();

        String wrapDek(byte[] rawDek, String externalKeyRef);

        byte[] unwrapDek(String wrappedDek, String externalKeyRef);
    }

    private final ConcurrentHashMap<Integer, byte[]> dekRing = new ConcurrentHashMap<>();
    private final AtomicInteger activeVersion = new AtomicInteger(0);
    private volatile DbCredentialCrypto legacyCrypto;

    public KmsKeyRing() {
    }

    public KmsKeyRing(DbCredentialCrypto legacyCrypto) {
        this.legacyCrypto = legacyCrypto;
    }

    public void setLegacyCrypto(DbCredentialCrypto legacyCrypto) {
        this.legacyCrypto = legacyCrypto;
    }

    public DbCredentialCrypto getLegacyCrypto() {
        return legacyCrypto;
    }

    /**
     * 注册指定版本的数据加密密钥 (DEK) 到密钥环。
     */
    public void registerKeyVersion(int version, byte[] rawDek, boolean makeActive) {
        if (version < 1) {
            throw new IllegalArgumentException("KMS key version must be >= 1");
        }
        if (rawDek == null || rawDek.length != DEK_BYTES) {
            throw new IllegalArgumentException("DEK must be exactly 32 bytes (256-bit)");
        }
        dekRing.put(version, Arrays.copyOf(rawDek, DEK_BYTES));
        if (makeActive) {
            activeVersion.set(version);
        } else {
            activeVersion.compareAndSet(0, version);
        }
    }

    public int getActiveVersion() {
        return activeVersion.get();
    }

    public boolean hasVersionedKey() {
        int ver = activeVersion.get();
        return ver >= 1 && dekRing.containsKey(ver);
    }

    public boolean hasVersion(int version) {
        return dekRing.containsKey(version);
    }

    public Set<Integer> getLoadedVersions() {
        return Collections.unmodifiableSet(new TreeSet<>(dekRing.keySet()));
    }

    public void clearAll() {
        for (byte[] key : dekRing.values()) {
            if (key != null) {
                Arrays.fill(key, (byte) 0);
            }
        }
        dekRing.clear();
        activeVersion.set(0);
    }

    /**
     * 生成 256 位密码学强随机数据密钥 (DEK)。
     */
    public static byte[] generateRandomDek256() {
        byte[] key = new byte[DEK_BYTES];
        SECURE_RANDOM.nextBytes(key);
        return key;
    }

    /**
     * 计算不可逆密钥指纹（SHA-256），仅用于控制台展示与审计追踪，不泄露任何原始密钥字节。
     */
    public static String computeKeyFingerprint(byte[] rawDek) {
        if (rawDek == null || rawDek.length == 0) {
            throw new IllegalArgumentException("DEK bytes must not be empty");
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update("pacer-kms-dek-fingerprint-v1:".getBytes(StandardCharsets.UTF_8));
            md.update(rawDek);
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * 使用本地主密钥 (KEK) 封装 DEK 以便安全落库。
     */
    public static String wrapDekWithMaster(byte[] rawDek, DbCredentialCrypto masterCrypto) {
        if (rawDek == null || rawDek.length != DEK_BYTES) {
            throw new IllegalArgumentException("DEK must be 32 bytes");
        }
        if (masterCrypto == null) {
            throw new IllegalStateException("Master KEK crypto is not configured");
        }
        return masterCrypto.encrypt(Base64.getEncoder().encodeToString(rawDek));
    }

    /**
     * 使用本地主密钥 (KEK) 解封持久化密文为原始 32 字节 DEK。
     */
    public static byte[] unwrapDekWithMaster(String wrappedDek, DbCredentialCrypto masterCrypto) {
        if (wrappedDek == null || wrappedDek.isBlank()) {
            throw new IllegalArgumentException("Wrapped DEK must not be blank");
        }
        if (masterCrypto == null) {
            throw new IllegalStateException("Master KEK crypto is not configured");
        }
        String b64 = masterCrypto.decrypt(wrappedDek.trim());
        byte[] decoded = Base64.getDecoder().decode(b64);
        if (decoded.length != DEK_BYTES) {
            throw new IllegalStateException("Unwrapped DEK length mismatch: expected 32 bytes");
        }
        return decoded;
    }

    /**
     * 解析密文所使用的密钥版本号：
     * - {@code GCM:v{N}:...} 返回 {@code OptionalInt.of(N)} (N >= 1)
     * - 历史 {@code GCM:...} 返回 {@code OptionalInt.of(0)}
     * - 其他格式返回 {@code OptionalInt.empty()}
     */
    public static OptionalInt extractVersion(String ciphertext) {
        if (ciphertext == null || ciphertext.isEmpty()) {
            return OptionalInt.empty();
        }
        Matcher m = VERSIONED_CIPHER_PATTERN.matcher(ciphertext);
        if (m.matches()) {
            try {
                return OptionalInt.of(Integer.parseInt(m.group(1)));
            } catch (NumberFormatException ignored) {
                return OptionalInt.empty();
            }
        }
        if (ciphertext.startsWith(LEGACY_GCM_PREFIX)) {
            return OptionalInt.of(0);
        }
        return OptionalInt.empty();
    }

    public static boolean isVersionedFormat(String ciphertext) {
        return extractVersion(ciphertext).orElse(-1) >= 1;
    }

    /**
     * 使用当前激活版本的 DEK 进行 AES-256-GCM 加密，输出 {@code GCM:v{N}:<base64>}。
     * 若尚未初始化任何版本化密钥，自动回退至兼容的 v0 加密器。
     */
    public String encryptVersioned(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) {
            return "";
        }
        int ver = activeVersion.get();
        byte[] dek = ver >= 1 ? dekRing.get(ver) : null;
        if (dek == null) {
            DbCredentialCrypto fallback = this.legacyCrypto;
            if (fallback != null) {
                return fallback.encrypt(plaintext);
            }
            throw new IllegalStateException("KMS key ring has no active key version loaded");
        }
        try {
            byte[] iv = new byte[GCM_IV_LEN];
            SECURE_RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(dek, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return VERSIONED_PREFIX + ver + ":" + Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encrypt payload with KMS key v" + ver, e);
        }
    }

    /**
     * 解密密文：优先按 {@code GCM:v{N}:...} 路由到对应历史/当前版本 DEK；
     * 若为历史 {@code GCM:...} 或更早格式，则自动委托给兼容主密钥解密器。
     */
    public String decryptVersioned(String ciphertext) {
        if (ciphertext == null || ciphertext.isEmpty()) {
            return "";
        }
        Matcher m = VERSIONED_CIPHER_PATTERN.matcher(ciphertext);
        if (m.matches()) {
            int ver = Integer.parseInt(m.group(1));
            byte[] dek = dekRing.get(ver);
            if (dek == null) {
                throw new IllegalStateException("KMS key version v" + ver + " is not loaded in key ring");
            }
            try {
                byte[] combined = Base64.getDecoder().decode(m.group(2));
                if (combined.length <= GCM_IV_LEN) {
                    throw new IllegalArgumentException("Malformed versioned AES-GCM ciphertext");
                }
                byte[] iv = Arrays.copyOfRange(combined, 0, GCM_IV_LEN);
                byte[] payload = Arrays.copyOfRange(combined, GCM_IV_LEN, combined.length);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(dek, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
                byte[] plain = cipher.doFinal(payload);
                return new String(plain, StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to decrypt payload with KMS key v" + ver, e);
            }
        }

        DbCredentialCrypto fallback = this.legacyCrypto;
        if (fallback != null) {
            return fallback.decrypt(ciphertext);
        }
        throw new IllegalStateException("Unsupported ciphertext format and no legacy credential decryptor is available");
    }
}
