package com.wmdb.license;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LicenseVerifierTest {

    @Test
    void acceptsValidLicense() throws Exception {
        KeyPair kp = LicenseTestSupport.newKeyPair();
        String key = LicenseTestSupport.issue(LicenseTestSupport.payload("ENTERPRISE"), kp.getPrivate());
        LicensePayload p = new LicenseVerifier(kp.getPublic()).verify(key);
        assertEquals("ENTERPRISE", p.getEdition());
        assertEquals("测试客户", p.getLicensee());
    }

    @Test
    void toleratesWhitespaceFromCopyPaste() throws Exception {
        KeyPair kp = LicenseTestSupport.newKeyPair();
        String key = LicenseTestSupport.issue(LicenseTestSupport.payload("PROFESSIONAL"), kp.getPrivate());
        String wrapped = key.substring(0, 20) + "\n  " + key.substring(20) + "\n";
        assertEquals("PROFESSIONAL", new LicenseVerifier(kp.getPublic()).verify(wrapped).getEdition());
    }

    @Test
    void rejectsTamperedPayload() throws Exception {
        KeyPair kp = LicenseTestSupport.newKeyPair();
        String key = LicenseTestSupport.issue(LicenseTestSupport.payload("PROFESSIONAL"), kp.getPrivate());
        String[] parts = key.split("\\.");
        Map<String, Object> forged = LicenseTestSupport.payload("ENTERPRISE");
        String forgedBody = LicenseTestSupport.b64(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(forged));
        LicenseException e = assertThrows(LicenseException.class,
                () -> new LicenseVerifier(kp.getPublic()).verify(parts[0] + "." + forgedBody + "." + parts[2]));
        assertTrue(e.getMessage().contains("签名无效"));
    }

    @Test
    void rejectsLicenseSignedByAnotherKey() throws Exception {
        KeyPair vendor = LicenseTestSupport.newKeyPair();
        KeyPair attacker = LicenseTestSupport.newKeyPair();
        String key = LicenseTestSupport.issue(LicenseTestSupport.payload("ENTERPRISE"), attacker.getPrivate());
        assertThrows(LicenseException.class, () -> new LicenseVerifier(vendor.getPublic()).verify(key));
    }

    @Test
    void rejectsWrongProduct() throws Exception {
        KeyPair kp = LicenseTestSupport.newKeyPair();
        Map<String, Object> p = LicenseTestSupport.payload("ENTERPRISE");
        p.put("product", "pacer-desktop");
        String key = LicenseTestSupport.issue(p, kp.getPrivate());
        LicenseException e = assertThrows(LicenseException.class, () -> new LicenseVerifier(kp.getPublic()).verify(key));
        assertTrue(e.getMessage().contains("不适用"));
    }

    @Test
    void rejectsUnknownEditionAndBadDates() throws Exception {
        KeyPair kp = LicenseTestSupport.newKeyPair();
        Map<String, Object> p = LicenseTestSupport.payload("PLATINUM");
        assertThrows(LicenseException.class,
                () -> new LicenseVerifier(kp.getPublic()).verify(LicenseTestSupport.issue(p, kp.getPrivate())));
        Map<String, Object> q = LicenseTestSupport.payload("PROFESSIONAL");
        q.put("expiresAt", "31/12/2027");
        assertThrows(LicenseException.class,
                () -> new LicenseVerifier(kp.getPublic()).verify(LicenseTestSupport.issue(q, kp.getPrivate())));
    }

    @Test
    void rejectsGarbageAndMissingKey() throws Exception {
        KeyPair kp = LicenseTestSupport.newKeyPair();
        LicenseVerifier v = new LicenseVerifier(kp.getPublic());
        assertThrows(LicenseException.class, () -> v.verify(""));
        assertThrows(LicenseException.class, () -> v.verify("hello"));
        assertThrows(LicenseException.class, () -> v.verify("PACER1.@@@.###"));
        assertThrows(LicenseException.class, () -> new LicenseVerifier(null).verify("PACER1.a.b"));
    }

    @Test
    void parsesPublicKeyAsBase64OrPem() throws Exception {
        KeyPair kp = LicenseTestSupport.newKeyPair();
        String b64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        assertEquals(kp.getPublic(), LicenseVerifier.parsePublicKey(b64));
        String pem = "-----BEGIN PUBLIC KEY-----\n" + b64 + "\n-----END PUBLIC KEY-----\n";
        assertEquals(kp.getPublic(), LicenseVerifier.parsePublicKey(pem));
    }

    /** Node 签发工具生成的夹具：证明两端格式互通。 */
    @Test
    void verifiesLicenseIssuedByNodeTool() throws Exception {
        PublicKey pub = LicenseVerifier.parsePublicKey(read("license/fixture-public.key"));
        LicensePayload p = new LicenseVerifier(pub).verify(read("license/fixture-professional.lic"));
        assertEquals("PROFESSIONAL", p.getEdition());
        assertEquals("LIC-FIXTURE-1", p.getId());
        assertEquals("Fixture Customer 测试", p.getLicensee());
    }

    private static String read(String resource) throws Exception {
        return Files.readString(Path.of(LicenseVerifierTest.class.getClassLoader().getResource(resource).toURI()),
                StandardCharsets.UTF_8);
    }
}
