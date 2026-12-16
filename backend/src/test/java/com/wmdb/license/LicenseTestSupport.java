package com.wmdb.license;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** 在测试中现场生成密钥并签发授权码，不依赖任何真实私钥。 */
final class LicenseTestSupport {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private LicenseTestSupport() {
    }

    static KeyPair newKeyPair() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    static Map<String, Object> payload(String edition) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("v", 1);
        p.put("id", "LIC-TEST-1");
        p.put("product", "pacer-server");
        p.put("edition", edition);
        p.put("licensee", "测试客户");
        p.put("issuedAt", "2026-01-01");
        return p;
    }

    static String issue(Map<String, Object> payload, PrivateKey key) throws Exception {
        String body = b64(MAPPER.writeValueAsBytes(payload));
        String input = "PACER1." + body;
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(key);
        s.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + b64(s.sign());
    }

    static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
