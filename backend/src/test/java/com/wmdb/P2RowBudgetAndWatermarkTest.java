package com.wmdb;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.ExportArchiveSecurityMapper;
import com.wmdb.mapper.SensitiveRowBudgetConfigMapper;
import com.wmdb.mapper.SensitiveRowBudgetUsageMapper;
import com.wmdb.model.DataExportTask;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.ExportArchiveSecurity;
import com.wmdb.model.NotificationConfigDTO;
import com.wmdb.model.SensitiveRowBudgetConfig;
import com.wmdb.model.SensitiveRowBudgetUsage;
import com.wmdb.model.SysUser;
import com.wmdb.security.BlindWatermarkCodec;
import com.wmdb.service.AuditChainService;
import com.wmdb.service.EmailService;
import com.wmdb.service.ExportArchiveCryptoService;
import com.wmdb.service.NotificationConfigService;
import com.wmdb.service.NotificationService;
import com.wmdb.service.SensitiveRowBudgetService;
import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.exception.ZipException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * P2 防拖库日累计敏感行配额、零宽字符盲水印编解码与 AES-256 加密导出归档单元测试
 */
class P2RowBudgetAndWatermarkTest {

    @BeforeEach
    void setUpTenant() {
        TenantContextHolder.setTenantId("1");
    }

    @AfterEach
    void tearDownTenant() {
        TenantContextHolder.clear();
    }

    // ==================== 1. BlindWatermarkCodec 零宽字符盲水印 ====================

    @Test
    void blindWatermarkRoundtripEmbedDecodeStripAndFingerprint() {
        long epochSec = 1766641737L;
        String invisible = BlindWatermarkCodec.encodeInvisible("alice_dba", "tenant_a", epochSec, "query_export");

        assertTrue(invisible.startsWith(BlindWatermarkCodec.START_SENTINEL));
        assertTrue(invisible.endsWith(BlindWatermarkCodec.END_SENTINEL));
        assertEquals("", BlindWatermarkCodec.strip(invisible));

        String original = "张三,138****0001,北京市海淀区";
        String embedded = BlindWatermarkCodec.embedInText(original, "alice_dba", "tenant_a", epochSec, "query_export");

        assertNotEquals(original, embedded);
        assertEquals(original, BlindWatermarkCodec.strip(embedded));

        Optional<BlindWatermarkCodec.WatermarkPayload> decodedOpt = BlindWatermarkCodec.decode(embedded);
        assertTrue(decodedOpt.isPresent(), "应能从嵌入文本中精准提取盲水印");
        BlindWatermarkCodec.WatermarkPayload payload = decodedOpt.get();
        assertEquals("v1", payload.getVersion());
        assertEquals("alice_dba", payload.getUsername());
        assertEquals("tenant_a", payload.getTenantId());
        assertEquals(epochSec, payload.getEpochSec());
        assertEquals("query_export", payload.getSourceTag());
        assertTrue(payload.isValid());
        assertEquals(
                BlindWatermarkCodec.fingerprint("alice_dba", "tenant_a", epochSec, "query_export"),
                payload.getFingerprint()
        );
        assertEquals(16, payload.getFingerprint().length());
    }

    @Test
    void blindWatermarkRejectsTamperedCrc8Payload() {
        long epochSec = 1766641800L;
        String embedded = BlindWatermarkCodec.embedInText("敏感客户清单", "bob", "1", epochSec, "csv");

        // 定位定界符之间的零宽比特流并翻转其中一个比特，破坏 CRC-8 校验和
        int start = embedded.indexOf(BlindWatermarkCodec.START_SENTINEL);
        assertTrue(start >= 0);
        int bitPos = start + BlindWatermarkCodec.START_SENTINEL.length() + 12;
        char originalBit = embedded.charAt(bitPos);
        char flippedBit = (originalBit == BlindWatermarkCodec.BIT_ZERO)
                ? BlindWatermarkCodec.BIT_ONE
                : BlindWatermarkCodec.BIT_ZERO;

        String tampered = embedded.substring(0, bitPos) + flippedBit + embedded.substring(bitPos + 1);
        assertTrue(BlindWatermarkCodec.decode(tampered).isEmpty(), "被篡改比特的盲水印必须因 CRC-8 校验失败而被拒绝");

        // 构造一个带错误 CRC-8 的合法 UTF-8 载荷帧，也必须被拒绝
        String badPayload = "v1|bob|1|" + epochSec + "|csv|ff";
        if (BlindWatermarkCodec.crc8Hex("v1|bob|1|" + epochSec + "|csv").equalsIgnoreCase("ff")) {
            badPayload = "v1|bob|1|" + epochSec + "|csv|00";
        }
        StringBuilder forged = new StringBuilder(BlindWatermarkCodec.START_SENTINEL);
        for (byte b : badPayload.getBytes(StandardCharsets.UTF_8)) {
            for (int bit = 7; bit >= 0; bit--) {
                forged.append(((b >> bit) & 1) == 1 ? BlindWatermarkCodec.BIT_ONE : BlindWatermarkCodec.BIT_ZERO);
            }
        }
        forged.append(BlindWatermarkCodec.END_SENTINEL);
        assertTrue(BlindWatermarkCodec.decode("leak:" + forged).isEmpty(), "伪造的错误 CRC-8 载荷必须被拒绝");
    }

    @Test
    void blindWatermarkMultiLineCsvPreservesVisibleCellsAndLeadingBom() {
        long epochSec = 1766641900L;
        String header = "\uFEFF# WATERMARK | Pacer 受控导出";
        String row1 = "1001,\"王五,VIP\",139****8888,622202******9999";
        String row2 = "1002,李四,137****6666,3101**********1234";

        String wmHeader = BlindWatermarkCodec.embedInText(header, "carol", "1", epochSec, "export_99");
        String wmRow1 = BlindWatermarkCodec.embedInText(row1, "carol", "1", epochSec, "export_99");
        String wmRow2 = BlindWatermarkCodec.embedInText(row2, "carol", "1", epochSec, "export_99");
        String fullCsv = wmHeader + "\r\n" + wmRow1 + "\r\n" + wmRow2 + "\r\n";

        // 保留前导 UTF-8 BOM 与每行 CSV 列结构
        assertTrue(wmHeader.startsWith("\uFEFF#"));
        assertEquals(header + "\r\n" + row1 + "\r\n" + row2 + "\r\n", BlindWatermarkCodec.strip(fullCsv));

        // 即使泄密者仅复制了第 2 行局部内容，依然可溯源
        Optional<BlindWatermarkCodec.WatermarkPayload> row2Decoded = BlindWatermarkCodec.decode(wmRow2);
        assertTrue(row2Decoded.isPresent());
        assertEquals("carol", row2Decoded.get().getUsername());
        assertEquals("export_99", row2Decoded.get().getSourceTag());

        // 验证多行整文提取全部 3 枚水印
        assertEquals(3, BlindWatermarkCodec.decodeAll(fullCsv).size());
    }

    // ==================== 2. SensitiveRowBudgetService 敏感行配额与熔断 ====================

    @Test
    void sensitivityClassificationCoversL4L3L2L1AndPicksHighestLevel() {
        assertEquals("L1", SensitiveRowBudgetService.classifySensitivityLevel(null));
        assertEquals("L1", SensitiveRowBudgetService.classifySensitivityLevel(List.of()));
        assertEquals("L1", SensitiveRowBudgetService.classifySensitivityLevel(List.of(rule("NONE"))));

        assertEquals("L2", SensitiveRowBudgetService.classifySensitivityLevel(List.of(rule("EMAIL"))));
        assertEquals("L2", SensitiveRowBudgetService.classifySensitivityLevel(List.of(rule("NAME"), rule("CUSTOM"))));
        assertEquals("L2", SensitiveRowBudgetService.classifySensitivityLevel(List.of(rule("CUSTOM_REGEX"))));

        assertEquals("L3", SensitiveRowBudgetService.classifySensitivityLevel(List.of(rule("EMAIL"), rule("PHONE"))));
        assertEquals("L3", SensitiveRowBudgetService.classifySensitivityLevel(List.of(rule("ADDRESS"))));
        assertEquals("L3", SensitiveRowBudgetService.classifySensitivityLevel(List.of(rule("SALARY"))));

        assertEquals("L4", SensitiveRowBudgetService.classifySensitivityLevel(List.of(rule("PHONE"), rule("ID_CARD"))));
        assertEquals("L4", SensitiveRowBudgetService.classifySensitivityLevel(List.of(rule("BANK_CARD"))));
        assertEquals("L4", SensitiveRowBudgetService.classifySensitivityLevel(List.of(rule("PASSPORT"))));
    }

    @Test
    void rowBudgetAccumulatesAlertsCircuitBreaksAndResetsCleanly() {
        SensitiveRowBudgetConfigMapper configMapper = mock(SensitiveRowBudgetConfigMapper.class);
        SensitiveRowBudgetUsageMapper usageMapper = mock(SensitiveRowBudgetUsageMapper.class);
        NotificationConfigService notificationConfigService = mock(NotificationConfigService.class);
        AuditChainService auditChainService = mock(AuditChainService.class);

        SensitiveRowBudgetConfig cfg = SensitiveRowBudgetConfig.builder()
                .id(1L)
                .tenantId("1")
                .enabled(true)
                .l4DailyLimit(100L)
                .l3DailyLimit(200L)
                .l2DailyLimit(500L)
                .l1DailyLimit(1000L)
                .alertThresholdPct(80)
                .circuitBreakEnabled(true)
                .build();
        when(configMapper.selectOne(any())).thenReturn(cfg);

        NotificationConfigDTO notifyCfg = NotificationConfigDTO.builder()
                .dingtalk(NotificationConfigDTO.DingtalkConfig.builder()
                        .enabled(true)
                        .webhookUrl("https://oapi.dingtalk.com/robot/send?access_token=test")
                        .build())
                .build();
        when(notificationConfigService.getRawConfig()).thenReturn(notifyCfg);

        // 使用内存台账模拟单用户单级持久化读写
        Map<String, SensitiveRowBudgetUsage> store = new LinkedHashMap<>();
        AtomicLong seq = new AtomicLong(1L);

        when(usageMapper.selectOne(any())).thenAnswer(inv -> {
            // 当前测试仅操作 alice 的 L4，直接返回存储中的对应记录
            return store.get("alice|L4");
        });
        when(usageMapper.insert(any(SensitiveRowBudgetUsage.class))).thenAnswer(inv -> {
            SensitiveRowBudgetUsage u = inv.getArgument(0);
            if (u.getId() == null) {
                u.setId(seq.getAndIncrement());
            }
            store.put(u.getUsername() + "|" + u.getSensitivityLevel(), u);
            return 1;
        });
        when(usageMapper.updateById(any(SensitiveRowBudgetUsage.class))).thenAnswer(inv -> {
            SensitiveRowBudgetUsage u = inv.getArgument(0);
            store.put(u.getUsername() + "|" + u.getSensitivityLevel(), u);
            return 1;
        });
        when(usageMapper.selectList(any(Wrapper.class))).thenAnswer(inv -> new ArrayList<>(store.values()));

        SensitiveRowBudgetService service = new SensitiveRowBudgetService(
                configMapper, usageMapper, null, notificationConfigService, auditChainService);

        SysUser alice = SysUser.builder().id(10L).username("alice").realName("Alice").role("DEV").build();
        SysUser admin = SysUser.builder().id(1L).username("sec_admin").realName("SecAdmin").role("SEC_ADMIN").build();

        // 1. 首次查询 50 行（50/100，未达 80% 预警线）
        SensitiveRowBudgetService.BudgetCheckOutcome r1 = service.checkAndConsume(alice, "L4", 50L, 100L, "crm_db");
        assertTrue(r1.isAllowed());
        assertEquals(0L, r1.getConsumedBefore());
        assertEquals(50L, r1.getConsumedAfter());
        assertEquals(50L, r1.getRemainingRows());
        assertFalse(r1.isAlertTriggered());
        verify(notificationConfigService, never()).sendDingtalkMessage(anyString(), anyString());

        // 2. 第二次翻页 35 行（累计 85/100 >= 80%，放行并触发首次预警）
        SensitiveRowBudgetService.BudgetCheckOutcome r2 = service.checkAndConsume(alice, "L4", 35L, 100L, "crm_db");
        assertTrue(r2.isAllowed());
        assertEquals(50L, r2.getConsumedBefore());
        assertEquals(85L, r2.getConsumedAfter());
        assertEquals(15L, r2.getRemainingRows());
        assertTrue(r2.isAlertTriggered());
        verify(notificationConfigService, times(1)).sendDingtalkMessage(contains("预警"), anyString());

        // 3. 第三次翻页 10 行（累计 95/100，已发送过预警不重复轰炸）
        SensitiveRowBudgetService.BudgetCheckOutcome r3 = service.checkAndConsume(alice, "L4", 10L, 100L, "crm_db");
        assertTrue(r3.isAllowed());
        assertEquals(95L, r3.getConsumedAfter());
        assertFalse(r3.isAlertTriggered());
        verify(notificationConfigService, times(1)).sendDingtalkMessage(anyString(), anyString());

        // 4. 第四次翻页 20 行（预计 115 > 100，触发熔断并抛出 A0429，上报安全审计与高优告警）
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.checkAndConsume(alice, "L4", 20L, 100L, "crm_db"));
        assertEquals("A0429", ex.getCode());
        assertTrue(ex.getMessage().contains("安全熔断"));
        assertTrue(ex.getMessage().contains("L4"));
        assertTrue(ex.getMessage().contains("100"));
        assertTrue(Boolean.TRUE.equals(store.get("alice|L4").getCircuitBroken()));
        verify(notificationConfigService, times(1)).sendDingtalkMessage(contains("安全熔断"), anyString());
        verify(auditChainService, times(1))
                .appendAuditLog(isNull(), eq("alice"), contains("ROW_BUDGET_CIRCUIT_BREAK"), eq(0L), eq("ROW_BUDGET_BLOCKED"), anyString());

        // 5. 熔断后继续尝试翻页 1 行仍被拦截
        BusinessException exAgain = assertThrows(BusinessException.class,
                () -> service.checkAndConsume(alice, "L4", 1L, 100L, "crm_db"));
        assertEquals("A0429", exAgain.getCode());

        // 6. 管理员重置 alice 配额后，状态清零并恢复正常查询
        Map<String, Object> resetRes = service.resetUserBudget(admin, "alice");
        assertEquals("alice", resetRes.get("username"));
        assertEquals(1, resetRes.get("resetCount"));
        assertEquals(0L, store.get("alice|L4").getRowsConsumed());
        assertFalse(Boolean.TRUE.equals(store.get("alice|L4").getCircuitBroken()));
        assertFalse(Boolean.TRUE.equals(store.get("alice|L4").getAlertSent()));

        SensitiveRowBudgetService.BudgetCheckOutcome afterReset = service.checkAndConsume(alice, "L4", 40L, 100L, "crm_db");
        assertTrue(afterReset.isAllowed());
        assertEquals(0L, afterReset.getConsumedBefore());
        assertEquals(40L, afterReset.getConsumedAfter());
        assertEquals(60L, afterReset.getRemainingRows());
    }

    // ==================== 3. ExportArchiveCryptoService AES-256 加密归档与带外分发 ====================

    @Test
    void exportArchiveCreatesAes256ZipDeletesPlainCsvAndDeliversPasswordOutOfBand(@TempDir Path tempDir) throws Exception {
        ExportArchiveSecurityMapper securityMapper = mock(ExportArchiveSecurityMapper.class);
        NotificationService notificationService = mock(NotificationService.class);
        NotificationConfigService notificationConfigService = mock(NotificationConfigService.class);
        EmailService emailService = mock(EmailService.class);
        AuditChainService auditChainService = mock(AuditChainService.class);

        when(securityMapper.selectOne(any())).thenReturn(null);
        when(securityMapper.insert(any(ExportArchiveSecurity.class))).thenAnswer(inv -> {
            ExportArchiveSecurity rec = inv.getArgument(0);
            rec.setId(77L);
            return 1;
        });

        // 模拟企微未启用，自动降级至个人邮箱发送解压密码
        when(notificationConfigService.getRawConfig()).thenReturn(NotificationConfigDTO.builder()
                .wechat(NotificationConfigDTO.WechatConfig.builder().enabled(false).build())
                .build());
        when(emailService.isEmailConfigured()).thenReturn(true);
        when(emailService.sendHtmlEmail(eq("dave@example.com"), anyString(), anyString())).thenReturn(true);

        ExportArchiveCryptoService cryptoService = new ExportArchiveCryptoService(
                securityMapper, notificationService, notificationConfigService, emailService, auditChainService, null);

        Path plainCsv = tempDir.resolve("pacer_export_42_raw.csv");
        String expectedCsvContent = "\uFEFFid,name,phone\r\n1,张三,138****0001\r\n2,李四,139****0002\r\n";
        Files.writeString(plainCsv, expectedCsvContent, StandardCharsets.UTF_8);

        DataExportTask task = DataExportTask.builder()
                .id(42L)
                .tenantId("1")
                .applicantUsername("dave")
                .applicantName("Dave")
                .instanceId(5L)
                .instanceName("prod-orders")
                .dbName("order_db")
                .build();
        SysUser applicant = SysUser.builder()
                .id(20L)
                .username("dave")
                .realName("Dave")
                .email("dave@example.com")
                .build();

        ExportArchiveCryptoService.ArchiveResult result = cryptoService.packageAndDeliverPassword(task, plainCsv, applicant);

        // 1. 临时明文 CSV 必须被彻底删除，仅保留 AES-256 加密 ZIP
        assertFalse(Files.exists(plainCsv), "加密封装后必须安全删除临时明文 CSV");
        assertNotNull(result.getZipPath());
        assertTrue(Files.isRegularFile(result.getZipPath()));
        assertEquals("pacer_export_42.zip", result.getFileName());
        assertEquals("ENCRYPTED_ZIP", result.getArchiveFormat());
        assertEquals("EMAIL", result.getDeliveryChannel());
        assertEquals("DELIVERED", result.getDeliveryStatus());
        assertTrue(result.getFileSizeBytes() > 0L);
        assertEquals(64, result.getPasswordSha256().length());
        assertNotNull(result.getWatermarkFingerprint());
        assertEquals(77L, result.getSecurityRecordId());

        // 2. 捕获带外下发的邮件正文并提取一次性密码
        ArgumentCaptor<String> htmlCaptor = ArgumentCaptor.forClass(String.class);
        verify(emailService, times(1)).sendHtmlEmail(eq("dave@example.com"), contains("#42"), htmlCaptor.capture());
        String emailHtml = htmlCaptor.getValue();

        Matcher m = Pattern.compile("<code[^>]*font-size:22px[^>]*>([^<]{16})</code>").matcher(emailHtml);
        assertTrue(m.find(), "带外邮件必须包含 16 位一次性解压密码");
        String deliveredPassword = m.group(1);
        assertEquals(16, deliveredPassword.length());
        assertEquals(ExportArchiveCryptoService.sha256Hex(deliveredPassword), result.getPasswordSha256());

        // 3. 验证持久化记录仅保存密码 SHA-256 哈希而不含明文
        ArgumentCaptor<ExportArchiveSecurity> secCaptor = ArgumentCaptor.forClass(ExportArchiveSecurity.class);
        verify(securityMapper, times(1)).insert(secCaptor.capture());
        ExportArchiveSecurity savedSec = secCaptor.getValue();
        assertEquals(42L, savedSec.getExportTaskId());
        assertEquals(result.getPasswordSha256(), savedSec.getPasswordSha256());
        assertEquals("EMAIL", savedSec.getDeliveryChannel());
        assertEquals("DELIVERED", savedSec.getDeliveryStatus());
        assertNotEquals(deliveredPassword, savedSec.getPasswordSha256());

        // 4. 错误密码解压必须失败
        Path wrongExtractDir = tempDir.resolve("wrong-extract");
        Files.createDirectories(wrongExtractDir);
        try (ZipFile wrongZip = new ZipFile(result.getZipPath().toFile(), "WrongPassword!99".toCharArray())) {
            assertTrue(wrongZip.isEncrypted(), "归档必须是加密 ZIP");
            assertThrows(ZipException.class, () -> wrongZip.extractAll(wrongExtractDir.toString()));
        }

        // 5. 正确密码解压必须完整还原原始明文 CSV
        Path rightExtractDir = tempDir.resolve("right-extract");
        Files.createDirectories(rightExtractDir);
        try (ZipFile rightZip = new ZipFile(result.getZipPath().toFile(), deliveredPassword.toCharArray())) {
            rightZip.extractAll(rightExtractDir.toString());
        }
        Path extractedCsv = rightExtractDir.resolve("pacer_export_42.csv");
        assertTrue(Files.isRegularFile(extractedCsv));
        assertEquals(expectedCsvContent, Files.readString(extractedCsv, StandardCharsets.UTF_8));

        // 6. 验证未向公共通知群泄露密码
        verify(notificationConfigService, never()).sendDingtalkMessage(anyString(), anyString());
        verify(notificationConfigService, never()).sendFeishuMessage(anyString(), anyString(), anyString(), any());
        verify(auditChainService, times(1))
                .appendAuditLog(eq(42L), eq("dave"), contains("EXPORT_ARCHIVE_ENCRYPTED"), eq(0L), eq("EXPORT_ENCRYPTED"), isNull());
    }

    private static DataMaskingRule rule(String ruleType) {
        return DataMaskingRule.builder()
                .ruleType(ruleType)
                .status(1)
                .build();
    }
}
