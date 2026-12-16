package com.wmdb.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.SysUser;
import com.wmdb.security.DbCredentialCrypto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

/**
 * RFC 6238 TOTP 双因素认证（2FA）服务（F4）
 * <p>
 * 兼容 Google Authenticator、Microsoft Authenticator、1Password、企业微信/飞书身份验证器：
 * - 纯 Java HMAC-SHA1 实现（30 秒时间步长、6 位动态码、支持 ±1 步长时钟偏差容忍）；
 * - 密钥经 {@link DbCredentialCrypto} 加密落库，并提供 8 组一次性应急恢复码（SHA-256 摘要存储）。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TotpService {

    private static final String BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final long TIME_STEP_SECONDS = 30L;

    private final SysUserMapper sysUserMapper;
    private final DbCredentialCrypto credentialCrypto;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private BrandingService brandingService;

    public Map<String, Object> beginSetup(SysUser user) {
        if (user == null) throw new BusinessException("A0220", "未登录");
        String secret = generateBase32Secret(20);
        String issuer = brandingService != null ? brandingService.getProductName() : "Pacer";
        String account = user.getUsername() != null ? user.getUsername() : "user";
        String otpAuthUri = "otpauth://totp/"
                + urlEnc(issuer + ":" + account)
                + "?secret=" + secret
                + "&issuer=" + urlEnc(issuer)
                + "&algorithm=SHA1&digits=6&period=30";

        // 暂存未激活密钥（totpEnabled 保持 0，待用户输入首枚动态码确认后再激活）
        user.setTotpSecretCipher(credentialCrypto.encrypt(secret));
        sysUserMapper.updateById(user);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("secret", secret);
        out.put("otpAuthUri", otpAuthUri);
        out.put("issuer", issuer);
        out.put("account", account);
        return out;
    }

    public Map<String, Object> confirmEnable(SysUser user, String code) {
        if (user == null) throw new BusinessException("A0220", "未登录");
        if (user.getTotpSecretCipher() == null || user.getTotpSecretCipher().isBlank()) {
            throw new BusinessException("A0400", "请先点击【生成 2FA 密钥】再完成绑定验证");
        }
        String secret = credentialCrypto.decrypt(user.getTotpSecretCipher());
        if (!verifyTotpCode(secret, code, System.currentTimeMillis())) {
            throw new BusinessException("A0400", "6 位动态验证码不正确或已过期，请核对验证器时间后重试");
        }
        List<String> plainRecoveryCodes = generateRecoveryCodes(8);
        List<String> hashed = plainRecoveryCodes.stream().map(TotpService::sha256Hex).toList();
        try {
            user.setTotpRecoveryCodes(objectMapper.writeValueAsString(hashed));
        } catch (Exception e) {
            user.setTotpRecoveryCodes("[]");
        }
        user.setTotpEnabled(1);
        sysUserMapper.updateById(user);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", true);
        out.put("recoveryCodes", plainRecoveryCodes);
        out.put("message", "双因素认证 (2FA) 已成功启用，请妥善保存以下一次性恢复码");
        return out;
    }

    public void disable(SysUser user, String code) {
        if (user == null) throw new BusinessException("A0220", "未登录");
        if (Integer.valueOf(1).equals(user.getTotpEnabled())) {
            if (!verifyUserCode(user, code)) {
                throw new BusinessException("A0400", "当前动态验证码或恢复码错误，无法关闭 2FA");
            }
        }
        user.setTotpEnabled(0);
        user.setTotpSecretCipher(null);
        user.setTotpRecoveryCodes(null);
        sysUserMapper.updateById(user);
    }

    public boolean isTotpEnabled(SysUser user) {
        return user != null && Integer.valueOf(1).equals(user.getTotpEnabled())
                && user.getTotpSecretCipher() != null && !user.getTotpSecretCipher().isBlank();
    }

    /**
     * 校验用户的 6 位 TOTP 动态码或一次性应急恢复码（恢复码验证成功后立即作废）。
     */
    public boolean verifyUserCode(SysUser user, String rawCode) {
        if (user == null || rawCode == null || rawCode.isBlank()) return false;
        String code = rawCode.trim().replaceAll("\\s+", "");
        if (user.getTotpSecretCipher() != null && !user.getTotpSecretCipher().isBlank()) {
            String secret = credentialCrypto.decrypt(user.getTotpSecretCipher());
            if (verifyTotpCode(secret, code, System.currentTimeMillis())) {
                return true;
            }
        }
        // 回退校验一次性恢复码
        if (user.getTotpRecoveryCodes() != null && !user.getTotpRecoveryCodes().isBlank()) {
            try {
                List<String> hashes = new ArrayList<>(objectMapper.readValue(user.getTotpRecoveryCodes(), STRING_LIST));
                String inputHash = sha256Hex(code.toUpperCase(Locale.ROOT));
                if (hashes.remove(inputHash)) {
                    user.setTotpRecoveryCodes(objectMapper.writeValueAsString(hashes));
                    sysUserMapper.updateById(user);
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    public static boolean verifyTotpCode(String base32Secret, String code, long epochMillis) {
        if (base32Secret == null || base32Secret.isBlank() || code == null) return false;
        String clean = code.trim();
        if (!clean.matches("^\\d{6}$")) return false;
        long currentBucket = (epochMillis / 1000L) / TIME_STEP_SECONDS;
        for (long delta = -1; delta <= 1; delta++) {
            String expected = generateCodeForStep(base32Secret, currentBucket + delta);
            if (MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), clean.getBytes(StandardCharsets.UTF_8))) {
                return true;
            }
        }
        return false;
    }

    public static String generateCodeForStep(String base32Secret, long timeStep) {
        try {
            byte[] key = decodeBase32(base32Secret);
            byte[] data = ByteBuffer.allocate(8).putLong(timeStep).array();
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            byte[] hash = mac.doFinal(data);
            int offset = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[offset] & 0x7F) << 24)
                    | ((hash[offset + 1] & 0xFF) << 16)
                    | ((hash[offset + 2] & 0xFF) << 8)
                    | (hash[offset + 3] & 0xFF);
            int otp = binary % 1_000_000;
            return String.format("%06d", otp);
        } catch (Exception e) {
            throw new IllegalStateException("TOTP 计算异常", e);
        }
    }

    public static String generateBase32Secret(int byteLen) {
        byte[] bytes = new byte[byteLen];
        SECURE_RANDOM.nextBytes(bytes);
        return encodeBase32(bytes);
    }

    public static String encodeBase32(byte[] data) {
        StringBuilder sb = new StringBuilder();
        int buffer = 0;
        int bitsLeft = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xFF);
            bitsLeft += 8;
            while (bitsLeft >= 5) {
                sb.append(BASE32_ALPHABET.charAt((buffer >> (bitsLeft - 5)) & 0x1F));
                bitsLeft -= 5;
            }
        }
        if (bitsLeft > 0) {
            sb.append(BASE32_ALPHABET.charAt((buffer << (5 - bitsLeft)) & 0x1F));
        }
        return sb.toString();
    }

    public static byte[] decodeBase32(String input) {
        String clean = input.trim().toUpperCase(Locale.ROOT).replace("=", "").replaceAll("\\s+", "");
        byte[] out = new byte[clean.length() * 5 / 8];
        int buffer = 0;
        int bitsLeft = 0;
        int idx = 0;
        for (int i = 0; i < clean.length(); i++) {
            int val = BASE32_ALPHABET.indexOf(clean.charAt(i));
            if (val < 0) continue;
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out[idx++] = (byte) ((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return Arrays.copyOf(out, idx);
    }

    private static List<String> generateRecoveryCodes(int count) {
        List<String> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            byte[] buf = new byte[5];
            SECURE_RANDOM.nextBytes(buf);
            String hex = HexFormat.of().withUpperCase().formatHex(buf);
            list.add(hex.substring(0, 5) + "-" + hex.substring(5, 10));
        }
        return list;
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String urlEnc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
