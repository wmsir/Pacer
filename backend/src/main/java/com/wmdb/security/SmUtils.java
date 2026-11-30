package com.wmdb.security;

import cn.hutool.crypto.SmUtil;
import cn.hutool.crypto.asymmetric.KeyType;
import cn.hutool.crypto.asymmetric.SM2;
import cn.hutool.crypto.symmetric.SymmetricCrypto;
import org.bouncycastle.crypto.engines.SM2Engine;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * 国密 (SM) 算法工具类
 * <p>
 * 提供 SM2 非对称加密、SM3 哈希、SM4 对称加密。
 * 生产环境禁止使用内置演示 SM2 私钥，需通过环境变量 WMDB_SM2_PRIVATE_KEY / WMDB_SM2_PUBLIC_KEY 配置。
 * </p>
 */
public class SmUtils {

    private static final String DEV_PRIVATE_KEY_HEX = "3ff785ed8c545e64fe89877c5d095c4b5c7f9b07553239f63b7f202361a01cb4";
    private static final String DEV_PUBLIC_KEY_HEX = "04fea943c0bb2c03cefbf0e26eab00b5c7266c3fb7f47e8e80401a2b614315f2b89b0ba40eea69d3322e9942b317a7ecf8415ed7c73b026c02e3f568f0acdcc94e";

    private static volatile SM2 sm2Instance;
    private static volatile String activePublicKeyHex;

    static {
        SM2 sm2 = SmUtil.sm2(DEV_PRIVATE_KEY_HEX, DEV_PUBLIC_KEY_HEX);
        sm2.setMode(SM2Engine.Mode.C1C3C2);
        sm2Instance = sm2;
        activePublicKeyHex = DEV_PUBLIC_KEY_HEX;
    }

    /**
     * 使用外部注入的密钥对初始化 SM2（推荐生产通过环境变量配置）
     */
    public static synchronized void configureSm2(String privateKeyHex, String publicKeyHex) {
        if (privateKeyHex == null || privateKeyHex.trim().isEmpty()
                || publicKeyHex == null || publicKeyHex.trim().isEmpty()) {
            throw new IllegalStateException("SM2 private and public keys must not be blank");
        }
        SM2 sm2 = SmUtil.sm2(privateKeyHex.trim(), publicKeyHex.trim());
        sm2.setMode(SM2Engine.Mode.C1C3C2);
        sm2Instance = sm2;
        activePublicKeyHex = publicKeyHex.trim();
    }

    /**
     * 生产环境未配置独立 SM2 密钥对时禁用内置演示私钥，防止已知私钥泄露风险
     */
    public static synchronized void disableDefaultSm2ForProduction() {
        sm2Instance = null;
        activePublicKeyHex = "";
    }

    /**
     * 获取前端使用的 SM2 公钥
     */
    public static String getSm2PublicKey() {
        return activePublicKeyHex != null ? activePublicKeyHex : "";
    }

    /**
     * SM2 解密 (用于前端传输过来的加密密码)
     */
    public static String sm2Decrypt(String cipherText) {
        if (cipherText == null || cipherText.isEmpty()) {
            return cipherText;
        }
        SM2 instance = sm2Instance;
        if (instance == null) {
            throw new IllegalStateException("SM2 transport key is not configured for production environment");
        }
        try {
            String hex = cipherText.trim();
            if (!hex.startsWith("04")) {
                hex = "04" + hex;
            }
            return instance.decryptStr(hex, KeyType.PrivateKey);
        } catch (Exception e) {
            throw new RuntimeException("SM2 Decryption failed", e);
        }
    }

    /**
     * SM3 哈希（历史密码兼容与审计哈希链使用）
     */
    public static String sm3Hash(String rawStr) {
        return SmUtil.sm3(rawStr);
    }

    /**
     * SM3 常量时间密码比对
     */
    public static boolean sm3Matches(String rawStr, String sm3Hex) {
        if (rawStr == null || sm3Hex == null || sm3Hex.isEmpty()) {
            return false;
        }
        String computed = sm3Hash(rawStr);
        return MessageDigest.isEqual(
                computed.toLowerCase().getBytes(StandardCharsets.UTF_8),
                sm3Hex.trim().toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
    }

    /**
     * 派生固定 16 字节 SM4 密钥：标准 32 位 Hex 直接解码，否则基于 SHA-256 摘要截断，拒绝空密钥。
     */
    private static byte[] deriveSm4Key(String key) {
        if (key == null || key.trim().isEmpty()) {
            throw new IllegalStateException("SM4 encryption key must not be empty");
        }
        String trimmed = key.trim();
        if (trimmed.matches("^[0-9a-fA-F]{32}$")) {
            return cn.hutool.core.util.HexUtil.decodeHex(trimmed);
        }
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha256.digest(trimmed.getBytes(StandardCharsets.UTF_8));
            return Arrays.copyOf(digest, 16);
        } catch (Exception e) {
            throw new RuntimeException("Failed to derive SM4 key", e);
        }
    }

    /**
     * SM4 对称加密 (失败即显式抛错，严禁静默回退明文)
     */
    public static String sm4Encrypt(String data, String hexKey) {
        if (data == null) {
            return null;
        }
        try {
            byte[] keyBytes = deriveSm4Key(hexKey);
            SymmetricCrypto sm4 = SmUtil.sm4(keyBytes);
            return sm4.encryptHex(data);
        } catch (Exception e) {
            throw new RuntimeException("SM4 Encryption failed", e);
        }
    }

    /**
     * SM4 对称解密 (用于兼容历史数据库凭证解密)
     */
    public static String sm4Decrypt(String cipherHex, String hexKey) {
        try {
            byte[] keyBytes = deriveSm4Key(hexKey);
            SymmetricCrypto sm4 = SmUtil.sm4(keyBytes);
            return sm4.decryptStr(cipherHex);
        } catch (Exception e) {
            throw new RuntimeException("SM4 Decryption failed", e);
        }
    }
}
