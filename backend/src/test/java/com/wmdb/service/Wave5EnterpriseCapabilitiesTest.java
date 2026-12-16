package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.license.InstallationIdentity;
import com.wmdb.license.LicenseService;
import com.wmdb.mapper.AiUsageQuotaMapper;
import com.wmdb.model.AiUsageQuota;
import com.wmdb.model.DataExportTask;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Wave 5 离线单测：覆盖 F4（TOTP 2FA & LDAP 转义）、F5（gh-ost/pt-osc 命令构造）、
 * F6（水印头与 CSV 公式注入防护）、F9（AI 按人日配额）以及 B20/F11（硬件指纹与防时钟回拨）。
 */
class Wave5EnterpriseCapabilitiesTest {

    @Test
    void f4_totpGeneratesAndVerifiesRfc6238CodesAndEscapesLdap() {
        String secret = TotpService.generateBase32Secret(20);
        long now = 1_760_000_000_000L;
        long step = (now / 1000L) / 30L;
        String code = TotpService.generateCodeForStep(secret, step);
        assertTrue(code.matches("^\\d{6}$"));
        assertTrue(TotpService.verifyTotpCode(secret, code, now));
        assertTrue(TotpService.verifyTotpCode(secret, code, now + 29_000L));
        assertFalse(TotpService.verifyTotpCode(secret, "000000".equals(code) ? "111111" : "000000", now));

        assertEquals("alice\\2a\\28admin\\29", EnterpriseSsoService.escapeLdapFilterValue("alice*(admin)"));
        assertEquals("cn\\=bob\\,dc\\=x", EnterpriseSsoService.escapeLdapDnValue("cn=bob,dc=x"));
    }

    @Test
    void f5_onlineDdlParsesAlterAndBuildsSafeCommands() {
        OnlineDdlExecutorService.ParsedAlter parsed = OnlineDdlExecutorService.parseAlterTable(
                "ALTER TABLE `orders` ADD COLUMN `remark` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '备注';", "app_db");
        assertNotNull(parsed);
        assertEquals("app_db", parsed.database());
        assertEquals("orders", parsed.table());
        assertTrue(parsed.alterSpec().contains("ADD COLUMN"));

        DbInstance inst = new DbInstance();
        inst.setDbType("mysql");
        inst.setHost("10.0.0.12");
        inst.setPort(3306);
        inst.setUsername("dba");
        inst.setInstanceConfig("{\"execParams\":{\"onlineDdlTool\":\"GH_OST\"}}");

        OnlineDdlExecutorService svc = new OnlineDdlExecutorService();
        assertEquals("GH_OST", svc.resolveToolForInstance(inst));
        List<String> ghostCmd = svc.buildCommand("GH_OST", inst, "secret", parsed, Path.of("/tmp/fake.cnf"));
        assertEquals("gh-ost", ghostCmd.get(0));
        assertTrue(ghostCmd.stream().anyMatch(a -> a.equals("--database=app_db")));
        assertTrue(ghostCmd.stream().anyMatch(a -> a.equals("--table=orders")));
        assertTrue(ghostCmd.stream().noneMatch(a -> a.contains("secret")), "Password must never appear in CLI args when defaults file is passed");

        List<String> ptCmd = svc.buildCommand("PT_OSC", inst, "secret", parsed, Path.of("/tmp/fake.cnf"));
        assertEquals("pt-online-schema-change", ptCmd.get(0));
        assertTrue(ptCmd.stream().anyMatch(a -> a.contains("D=app_db,t=orders")));
    }

    @Test
    void f6_exportWatermarkAndCsvFormulaProtection() {
        DataExportTask task = DataExportTask.builder()
                .id(88L).applicantUsername("dev1").applicantName("张三")
                .approverName("李DBA").instanceName("核心库").dbName("trade")
                .build();
        String header = DataExportService.buildWatermarkHeader(task);
        assertTrue(header.contains("# WATERMARK"));
        assertTrue(header.contains("#88"));
        assertTrue(header.contains("张三"));
        assertTrue(header.contains("trade"));

        assertEquals("'=CMD|'/C calc'!A0", DataExportService.escapeCsvCell("=CMD|'/C calc'!A0"));
        assertEquals("-123.45", DataExportService.escapeCsvCell("-123.45"));
        assertEquals("\"a,b\"", DataExportService.escapeCsvCell("a,b"));
    }

    @Test
    void f9_aiDailyQuotaEnforcesLimit() {
        AiUsageQuotaMapper mapper = mock(AiUsageQuotaMapper.class);
        PrivilegeGuard guard = mock(PrivilegeGuard.class);
        AiQuotaService svc = new AiQuotaService(mapper, guard);

        SysUser dev = new SysUser();
        dev.setUsername("dev_lin");

        // 模拟今日已使用 50 次（达到默认上限 50）
        when(mapper.selectOne(any())).thenReturn(AiUsageQuota.builder().username("dev_lin").callCount(50).build());
        BusinessException ex = assertThrows(BusinessException.class, () -> svc.consumeOrThrow(dev));
        assertEquals("A0429", ex.getCode());

        // 模拟今日使用 10 次 -> 正常扣减到 11
        AiUsageQuota under = AiUsageQuota.builder().id(1L).username("dev_lin").callCount(10).build();
        when(mapper.selectOne(any())).thenReturn(under);
        Map<String, Object> status = svc.consumeOrThrow(dev);
        assertEquals(11, status.get("usedToday"));
        assertEquals(39, status.get("remaining"));
    }

    @Test
    void b20_hardwareFingerprintAndClockRollbackDetection(@TempDir Path tempDir) throws Exception {
        String fp = InstallationIdentity.computeHardwareFingerprint();
        assertNotNull(fp);
        assertTrue(fp.matches("^HW-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}$"));
        assertEquals(fp, InstallationIdentity.computeHardwareFingerprint(), "Fingerprint should be deterministic on same host");

        // 模拟系统时间先位于 2027-06-10，随后被人为回拨至 2027-06-01
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
        KeyPair kp = kpg.generateKeyPair();
        DataSource ds = mock(DataSource.class);

        Clock futureClock = Clock.fixed(Instant.parse("2027-06-10T00:00:00Z"), ZoneOffset.UTC);
        var ctor = LicenseService.class.getDeclaredConstructor(DataSource.class, Path.class, String.class, Clock.class, java.security.PublicKey.class);
        ctor.setAccessible(true);
        LicenseService s1 = ctor.newInstance(ds, tempDir, "", futureClock, kp.getPublic());
        var checkMethod = LicenseService.class.getDeclaredMethod("checkAndRecordClockRollback");
        checkMethod.setAccessible(true);
        assertFalse((Boolean) checkMethod.invoke(s1), "First observation sets high-water mark");

        Clock rewoundClock = Clock.fixed(Instant.parse("2027-06-01T00:00:00Z"), ZoneOffset.UTC);
        LicenseService s2 = ctor.newInstance(ds, tempDir, "", rewoundClock, kp.getPublic());
        assertTrue((Boolean) checkMethod.invoke(s2), "Clock rewound by 9 days must be detected");
    }
}
