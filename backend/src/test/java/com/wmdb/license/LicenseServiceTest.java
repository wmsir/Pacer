package com.wmdb.license;

import com.wmdb.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LicenseServiceTest {

    private static final Clock TODAY = Clock.fixed(Instant.parse("2027-06-01T04:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path dataDir;

    private KeyPair keys;

    @BeforeEach
    void setUp() throws Exception {
        keys = LicenseTestSupport.newKeyPair();
    }

    private LicenseService service(String envKey, long instances, long users) throws Exception {
        return new LicenseService(dataSource(instances, users), dataDir, envKey, TODAY, keys.getPublic());
    }

    private static DataSource dataSource(long instances, long users) throws Exception {
        DataSource ds = mock(DataSource.class);
        Connection c = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(ds.getConnection()).thenReturn(c);
        when(c.createStatement()).thenReturn(st);
        when(st.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            ResultSet rs = mock(ResultSet.class);
            when(rs.next()).thenReturn(true);
            when(rs.getLong(1)).thenReturn(sql.contains("db_instance") ? instances : users);
            return rs;
        });
        return ds;
    }

    private String license(Map<String, Object> payload) throws Exception {
        return LicenseTestSupport.issue(payload, keys.getPrivate());
    }

    @Test
    void runsAsCommunityWithoutLicense() throws Exception {
        LicenseService s = service("", 0, 0);
        assertEquals(LicenseService.State.COMMUNITY, s.currentState());
        assertEquals(Edition.COMMUNITY, s.currentEdition());
        for (LicenseFeature f : LicenseFeature.values()) {
            assertFalse(s.isFeatureEnabled(f), f.name());
        }
        BusinessException e = assertThrows(BusinessException.class, () -> s.requireFeature(LicenseFeature.AI_ASSISTANT));
        assertEquals("A0402", e.getCode());
        assertTrue(s.getInstallationId().matches("PCR-[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}"));
    }

    @Test
    void installationIdIsStableAcrossRestarts() throws Exception {
        String first = service("", 0, 0).getInstallationId();
        assertEquals(first, service("", 0, 0).getInstallationId());
    }

    @Test
    void activationPersistsAndSurvivesRestart() throws Exception {
        LicenseService s = service("", 0, 0);
        s.activate(license(LicenseTestSupport.payload("PROFESSIONAL")));
        assertEquals(Edition.PROFESSIONAL, s.currentEdition());
        assertTrue(Files.exists(dataDir.resolve(LicenseService.LICENSE_FILE)));
        assertTrue(s.isFeatureEnabled(LicenseFeature.AI_ASSISTANT));
        assertFalse(s.isFeatureEnabled(LicenseFeature.OPEN_API));

        LicenseService restarted = service("", 0, 0);
        assertEquals(Edition.PROFESSIONAL, restarted.currentEdition());
        assertEquals(LicenseService.State.ACTIVE, restarted.currentState());

        restarted.deactivate();
        assertEquals(Edition.COMMUNITY, restarted.currentEdition());
        assertFalse(Files.exists(dataDir.resolve(LicenseService.LICENSE_FILE)));
    }

    @Test
    void invalidKeyIsRejectedAndNothingIsStored() throws Exception {
        LicenseService s = service("", 0, 0);
        KeyPair other = LicenseTestSupport.newKeyPair();
        String forged = LicenseTestSupport.issue(LicenseTestSupport.payload("ENTERPRISE"), other.getPrivate());
        assertThrows(BusinessException.class, () -> s.activate(forged));
        assertEquals(Edition.COMMUNITY, s.currentEdition());
        assertFalse(Files.exists(dataDir.resolve(LicenseService.LICENSE_FILE)));
    }

    @Test
    void envKeyTakesPrecedenceAndCannotBeReplacedFromConsole() throws Exception {
        LicenseService s = service(license(LicenseTestSupport.payload("ENTERPRISE")), 0, 0);
        assertEquals(Edition.ENTERPRISE, s.currentEdition());
        assertEquals("env", s.getStatus().get("source"));
        assertThrows(BusinessException.class, () -> s.activate(license(LicenseTestSupport.payload("PROFESSIONAL"))));
        assertThrows(BusinessException.class, s::deactivate);
    }

    @Test
    void expiryGivesGracePeriodThenFallsBack() throws Exception {
        Map<String, Object> inGrace = LicenseTestSupport.payload("PROFESSIONAL");
        inGrace.put("expiresAt", "2027-05-25"); // 7 天前到期，仍在 14 天宽限期内
        LicenseService s = service(license(inGrace), 0, 0);
        assertEquals(LicenseService.State.GRACE, s.currentState());
        assertEquals(Edition.PROFESSIONAL, s.currentEdition());
        assertTrue(String.valueOf(s.getStatus().get("message")).contains("宽限期还剩 7 天"));

        Map<String, Object> expired = LicenseTestSupport.payload("PROFESSIONAL");
        expired.put("expiresAt", "2027-05-01");
        LicenseService e = service(license(expired), 0, 0);
        assertEquals(LicenseService.State.EXPIRED, e.currentState());
        assertEquals(Edition.COMMUNITY, e.currentEdition());

        LicenseService console = service("", 0, 0);
        assertThrows(BusinessException.class, () -> console.activate(license(expired)));
    }

    @Test
    void installationBindingIsEnforced() throws Exception {
        LicenseService s = service("", 0, 0);
        Map<String, Object> wrong = LicenseTestSupport.payload("ENTERPRISE");
        wrong.put("installationId", "PCR-AAAA-BBBB-CCCC-DDDD");
        assertThrows(BusinessException.class, () -> s.activate(license(wrong)));

        Map<String, Object> right = LicenseTestSupport.payload("ENTERPRISE");
        right.put("installationId", s.getInstallationId());
        s.activate(license(right));
        assertEquals(Edition.ENTERPRISE, s.currentEdition());
        assertEquals(Boolean.TRUE, s.getStatus().get("boundToInstallation"));
    }

    @Test
    void quotasBlockOnlyNewAdditions() throws Exception {
        LicenseService full = service("", 3, 10);
        assertEquals("A0402", assertThrows(BusinessException.class, full::checkInstanceQuota).getCode());
        assertEquals("A0402", assertThrows(BusinessException.class, full::checkUserQuota).getCode());

        LicenseService room = service("", 2, 9);
        assertDoesNotThrow(room::checkInstanceQuota);
        assertDoesNotThrow(room::checkUserQuota);

        Map<String, Object> custom = LicenseTestSupport.payload("PROFESSIONAL");
        custom.put("maxInstances", 50);
        custom.put("maxUsers", -1);
        LicenseService big = service(license(custom), 49, 100_000);
        assertDoesNotThrow(big::checkInstanceQuota);
        assertDoesNotThrow(big::checkUserQuota);
        assertEquals(50, big.getStatus().get("maxInstances"));
    }

    @Test
    void explicitFeatureListOverridesEditionDefaults() throws Exception {
        Map<String, Object> p = LicenseTestSupport.payload("PROFESSIONAL");
        p.put("features", List.of("AI_ASSISTANT", "OPEN_API"));
        LicenseService s = service(license(p), 0, 0);
        assertTrue(s.isFeatureEnabled(LicenseFeature.AI_ASSISTANT));
        assertTrue(s.isFeatureEnabled(LicenseFeature.OPEN_API));
        assertFalse(s.isFeatureEnabled(LicenseFeature.DATA_MASKING));
    }

    @Test
    void corruptStoredFileFallsBackToCommunityWithoutCrashing() throws Exception {
        Files.writeString(dataDir.resolve(LicenseService.LICENSE_FILE), "PACER1.broken.key");
        LicenseService s = service("", 0, 0);
        assertEquals(LicenseService.State.INVALID, s.currentState());
        assertEquals(Edition.COMMUNITY, s.currentEdition());
    }

    @Test
    void buildWithoutPublicKeyIsCommunityOnly() throws Exception {
        LicenseService s = new LicenseService(dataSource(0, 0), dataDir, "", TODAY, null);
        assertEquals(Boolean.FALSE, s.getStatus().get("publicKeyPresent"));
        assertThrows(BusinessException.class, () -> s.activate(license(LicenseTestSupport.payload("ENTERPRISE"))));
    }
}
