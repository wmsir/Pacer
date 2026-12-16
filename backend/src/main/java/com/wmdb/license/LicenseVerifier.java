package com.wmdb.license;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Locale;

/**
 * 离线授权码校验器（无 Spring 依赖，便于单测与复用）。
 * <p>
 * 授权码格式：{@code PACER1.<base64url(payload JSON)>.<base64url(Ed25519 签名)>}，
 * 签名覆盖 {@code "PACER1." + base64url(payload)} 这一段 ASCII 文本，避免 JSON 规范化差异。
 * 私钥只保存在厂商手里，服务端只内置公钥，因此客户无法自行签发授权。
 * </p>
 */
public class LicenseVerifier {

    public static final String PREFIX = "PACER1";
    public static final String PRODUCT_SERVER = "pacer-server";
    public static final String PRODUCT_ALL = "pacer";
    private static final int MAX_LICENSE_LENGTH = 8 * 1024;

    private final PublicKey publicKey;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public LicenseVerifier(PublicKey publicKey) {
        this.publicKey = publicKey;
    }

    /**
     * 从 Base64 编码的 X.509 (SubjectPublicKeyInfo) DER 或 PEM 文本加载 Ed25519 公钥。
     */
    public static PublicKey parsePublicKey(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            throw new LicenseException("未配置授权公钥");
        }
        String body = encoded
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s+", "");
        try {
            byte[] der = Base64.getDecoder().decode(body);
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception e) {
            throw new LicenseException("授权公钥格式不正确", e);
        }
    }

    /**
     * 校验签名与字段完整性，返回已验证的内容。不判断是否过期，也不判断安装绑定，由调用方结合上下文判断。
     */
    public LicensePayload verify(String licenseKey) {
        if (publicKey == null) {
            throw new LicenseException("此构建未内置授权公钥，只能以社区版运行");
        }
        if (licenseKey == null || licenseKey.isBlank()) {
            throw new LicenseException("授权码为空");
        }
        String key = licenseKey.replaceAll("\\s+", "");
        if (key.length() > MAX_LICENSE_LENGTH) {
            throw new LicenseException("授权码长度异常");
        }
        String[] parts = key.split("\\.");
        if (parts.length != 3 || !PREFIX.equals(parts[0])) {
            throw new LicenseException("授权码格式不正确，应以 PACER1. 开头");
        }
        byte[] payloadBytes;
        byte[] signatureBytes;
        try {
            payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            signatureBytes = Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new LicenseException("授权码编码损坏，请完整复制后重试");
        }

        boolean signatureOk;
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey);
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            signatureOk = verifier.verify(signatureBytes);
        } catch (Exception e) {
            signatureOk = false;
        }
        if (!signatureOk) {
            throw new LicenseException("授权码签名无效：可能被修改过，或不是为本产品签发的");
        }

        LicensePayload payload;
        try {
            payload = objectMapper.readValue(new String(payloadBytes, StandardCharsets.UTF_8), LicensePayload.class);
        } catch (Exception e) {
            throw new LicenseException("授权码内容无法解析", e);
        }
        validateFields(payload);
        return payload;
    }

    private static void validateFields(LicensePayload p) {
        if (p.getV() == null || p.getV() != 1) {
            throw new LicenseException("不支持的授权格式版本，请升级 Pacer 后再导入");
        }
        if (p.getId() == null || p.getId().isBlank()) {
            throw new LicenseException("授权码缺少授权编号");
        }
        if (p.getLicensee() == null || p.getLicensee().isBlank()) {
            throw new LicenseException("授权码缺少被授权方");
        }
        String product = p.getProduct() == null ? "" : p.getProduct().trim().toLowerCase(Locale.ROOT);
        if (!PRODUCT_SERVER.equals(product) && !PRODUCT_ALL.equals(product)) {
            throw new LicenseException("该授权码不适用于 Pacer 服务端（适用产品：" + p.getProduct() + "）");
        }
        try {
            Edition.parse(p.getEdition());
        } catch (IllegalArgumentException e) {
            throw new LicenseException("授权码中的版本无效：" + p.getEdition());
        }
        parseDate(p.getIssuedAt(), "签发日期");
        if (p.getExpiresAt() != null && !p.getExpiresAt().isBlank()) {
            parseDate(p.getExpiresAt(), "到期日期");
        }
    }

    static LocalDate parseDate(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new LicenseException("授权码缺少" + label);
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new LicenseException(label + "格式不正确：" + raw);
        }
    }
}
