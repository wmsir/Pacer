package com.wmdb.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.model.QrLoginDTO;
import com.wmdb.service.QrLoginService;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AuthCenterJwtVerifierAndQrLoginTest {

    private static KeyPair generateRsaKeyPair() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        return kpg.generateKeyPair();
    }

    private static AuthCenterJwtVerifier createVerifierWithKey(
            JdbcTemplate jdbcTemplate, String kid, RSAPublicKey publicKey) {
        AuthCenterJwtVerifier verifier = new AuthCenterJwtVerifier(jdbcTemplate, new ObjectMapper());
        Map<String, RSAPublicKey> keys = new ConcurrentHashMap<>();
        keys.put(kid, publicKey);
        ReflectionTestUtils.setField(verifier, "jwksCache", keys);
        ReflectionTestUtils.setField(verifier, "lastFetchMillis", System.currentTimeMillis());
        return verifier;
    }

    private static String signToken(
            RSAPrivateKey privateKey, String kid, String audience, Long legacyOneidId, String role) {
        var builder = Jwts.builder()
                .header().keyId(kid).and()
                .issuer("https://fwpt.cn/auth")
                .subject("usr-uuid-001")
                .audience().add(audience).and()
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 300_000L))
                .claim("name", "Alice");
        if (legacyOneidId != null) {
            builder.claim("legacy_oneid_id", legacyOneidId);
        }
        if (role != null) {
            builder.claim("role", role);
        }
        return builder.signWith(privateKey, Jwts.SIG.RS256).compact();
    }

    @Test
    void acceptsPacerWebAndPacerIdeAudiencesAndReadsLegacyOneidClaim() throws Exception {
        KeyPair kp = generateRsaKeyPair();
        AuthCenterJwtVerifier verifier = createVerifierWithKey(null, "fwpt-k1", (RSAPublicKey) kp.getPublic());

        String webToken = signToken((RSAPrivateKey) kp.getPrivate(), "fwpt-k1", "pacer-web", 42L, "DBA");
        AuthCenterJwtVerifier.AuthCenterClaims webClaims = verifier.verify(webToken);
        assertNotNull(webClaims);
        assertEquals(42L, webClaims.getLegacyOneidId());
        assertEquals("DBA", webClaims.getRole());

        String ideToken = signToken((RSAPrivateKey) kp.getPrivate(), "fwpt-k1", "pacer-ide", 88L, "ADMIN");
        AuthCenterJwtVerifier.AuthCenterClaims ideClaims = verifier.verify(ideToken);
        assertNotNull(ideClaims);
        assertEquals(88L, ideClaims.getLegacyOneidId());

        String unknownAudToken = signToken((RSAPrivateKey) kp.getPrivate(), "fwpt-k1", "other-app", 99L, "USER");
        assertNull(verifier.verify(unknownAudToken), "Unknown audience must be rejected");
    }

    @Test
    void queriesAuthUserRoleCodeAndEnforcesDisabledStatusWithLegacyFallback() throws Exception {
        KeyPair kp = generateRsaKeyPair();
        AtomicReference<String> capturedUserSql = new AtomicReference<>();

        JdbcTemplate activeUserJdbc = new JdbcTemplate() {
            @Override
            public List<Map<String, Object>> queryForList(String sql, Object... args) {
                if (sql.contains("fwpt_auth.auth_user")) {
                    capturedUserSql.set(sql);
                    return List.of(Map.of(
                            "legacy_oneid_id", 777L,
                            "display_name", "Alice DB",
                            "email", "alice@fwpt.cn",
                            "phone", "13800138000",
                            "role_code", "SUPER_ADMIN",
                            "status", 1
                    ));
                }
                if (sql.contains("fwpt_auth.auth_credential")) {
                    return List.of(Map.of(
                            "cred_type", "USERNAME",
                            "identifier", "alice_u",
                            "verified", 1
                    ));
                }
                return List.of();
            }
        };

        AuthCenterJwtVerifier verifier = createVerifierWithKey(activeUserJdbc, "fwpt-k2", (RSAPublicKey) kp.getPublic());
        String tokenWithoutLegacy = signToken((RSAPrivateKey) kp.getPrivate(), "fwpt-k2", "pacer-web", null, null);
        AuthCenterJwtVerifier.AuthCenterClaims claims = verifier.verify(tokenWithoutLegacy);

        assertNotNull(claims);
        assertNotNull(capturedUserSql.get());
        assertTrue(capturedUserSql.get().contains("role_code"), "SQL must select role_code");
        assertFalse(capturedUserSql.get().contains("username"), "SQL must not select nonexistent username column");
        assertEquals(777L, claims.getLegacyOneidId(), "Should fall back to DB legacy_oneid_id when JWT omits it");
        assertEquals("SUPER_ADMIN", claims.getRole(), "Should map role_code from fwpt_auth.auth_user");
        assertEquals("alice_u", claims.getUsername(), "Should map USERNAME identifier from auth_credential");

        JdbcTemplate disabledUserJdbc = new JdbcTemplate() {
            @Override
            public List<Map<String, Object>> queryForList(String sql, Object... args) {
                if (sql.contains("fwpt_auth.auth_user")) {
                    return List.of(Map.of("status", 0, "role_code", "USER"));
                }
                return List.of();
            }
        };
        AuthCenterJwtVerifier disabledVerifier = createVerifierWithKey(disabledUserJdbc, "fwpt-k2", (RSAPublicKey) kp.getPublic());
        assertNull(disabledVerifier.verify(tokenWithoutLegacy), "Disabled auth_user (status=0) must be rejected");
    }

    @Test
    void qrLoginUsesConfiguredHttpsBaseUrlsWithoutWmdbLocal() {
        QrLoginService service = new QrLoginService(null, null, null);

        for (String channel : List.of("WECOM", "DINGTALK", "FEISHU", "SSO")) {
            QrLoginDTO dto = service.generateQr(channel);
            assertNotNull(dto.getQrUrl());
            assertFalse(dto.getQrUrl().contains("wmdb.local"), "QR URL must not contain wmdb.local: " + dto.getQrUrl());
            assertTrue(
                    dto.getQrUrl().contains("https%3A%2F%2Ffwpt.cn%2Fpacer%2Fqr%2Fcallback")
                            || dto.getQrUrl().startsWith("https://fwpt.cn/auth/login"),
                    "QR URL should default to https://fwpt.cn: " + dto.getQrUrl()
            );
        }

        ReflectionTestUtils.setField(service, "publicBaseUrl", "https://sql.example.com/");
        ReflectionTestUtils.setField(service, "qrLoginBaseUrl", "https://sql.example.com/pacer/");
        QrLoginDTO customSso = service.generateQr("SSO");
        assertTrue(customSso.getQrUrl().startsWith("https://sql.example.com/auth/login?"));
        assertTrue(customSso.getQrUrl().contains("https%3A%2F%2Fsql.example.com%2Fpacer%2Fqr%2Fcallback"));
    }
}
