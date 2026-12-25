package com.wmdb;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JwtBlacklistService;
import com.wmdb.security.KmsKeyRing;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.service.*;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.flowable.task.api.TaskQuery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * P3 企业级合规与安全基建综合单元测试：
 * 1. 三员分立职责隔离与角色互斥体检
 * 2. 高危操作二次身份核验 (Step-Up MFA)
 * 3. SCIM 2.0 恒定时间鉴权与入转调离 (Mover/Leaver) 自动处置
 * 4. KMS 版本化信封密钥环 (GCM:vN:) 与在线无感轮换
 * 5. SIEM RFC 5424 CEF / JSON 格式化、非阻塞队列与 WORM 归档
 */
class P3ComplianceScimKmsSiemTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 1. 三员分立 (Triad Separation) 互斥校验、领域边界与合规报告
    // =========================================================================

    @Test
    void triadSeparationEnforcesMutualExclusionAndDomainBoundaries() {
        // 静态角色冲突检测
        assertFalse(TriadComplianceService.findTriadConflicts("SYS_ADMIN,SEC_ADMIN").isEmpty());
        assertFalse(TriadComplianceService.findTriadConflicts("SYS_ADMIN,AUDIT_ADMIN").isEmpty());
        assertFalse(TriadComplianceService.findTriadConflicts("SEC_ADMIN,AUDIT_ADMIN").isEmpty());
        assertTrue(TriadComplianceService.findTriadConflicts("DEV,DBA").isEmpty());
        assertTrue(TriadComplianceService.findTriadConflicts("SYS_ADMIN,OPS").isEmpty());

        ComplianceTriadConfig strictCfg = ComplianceTriadConfig.builder()
                .tenantId("1")
                .triadEnabled(true)
                .strictMutualExclusion(true)
                .stepUpMfaEnabled(true)
                .stepUpTtlSeconds(300)
                .build();

        // 严格模式下拒绝 SYS_ADMIN + SEC_ADMIN 兼任，放行 DEV + DBA
        BusinessException conflictEx = assertThrows(BusinessException.class,
                () -> TriadComplianceService.validateRoleAssignment("SYS_ADMIN,SEC_ADMIN", strictCfg));
        assertEquals("A0403", conflictEx.getCode());
        assertDoesNotThrow(() -> TriadComplianceService.validateRoleAssignment("DEV,DBA", strictCfg));

        SysUser sysAdmin = SysUser.builder().id(1L).username("sys_op").role("SYS_ADMIN").status(1).build();
        SysUser secAdmin = SysUser.builder().id(2L).username("sec_op").role("SEC_ADMIN").status(1).build();
        SysUser auditAdmin = SysUser.builder().id(3L).username("aud_op").role("AUDIT_ADMIN").status(1).build();
        SysUser devUser = SysUser.builder().id(4L).username("dev_alice").role("DEV,DBA").status(1).build();

        // SYSTEM_OPS：允许 SYS_ADMIN，拒绝 SEC_ADMIN 与 AUDIT_ADMIN
        assertDoesNotThrow(() -> TriadComplianceService.enforceDomainBoundary(sysAdmin, TriadComplianceService.DOMAIN_SYSTEM_OPS, strictCfg));
        assertThrows(BusinessException.class, () -> TriadComplianceService.enforceDomainBoundary(secAdmin, TriadComplianceService.DOMAIN_SYSTEM_OPS, strictCfg));
        assertThrows(BusinessException.class, () -> TriadComplianceService.enforceDomainBoundary(auditAdmin, TriadComplianceService.DOMAIN_SYSTEM_OPS, strictCfg));

        // SECURITY_POLICY：允许 SEC_ADMIN，拒绝 SYS_ADMIN 与 AUDIT_ADMIN
        assertDoesNotThrow(() -> TriadComplianceService.enforceDomainBoundary(secAdmin, TriadComplianceService.DOMAIN_SECURITY_POLICY, strictCfg));
        assertThrows(BusinessException.class, () -> TriadComplianceService.enforceDomainBoundary(sysAdmin, TriadComplianceService.DOMAIN_SECURITY_POLICY, strictCfg));
        assertThrows(BusinessException.class, () -> TriadComplianceService.enforceDomainBoundary(auditAdmin, TriadComplianceService.DOMAIN_SECURITY_POLICY, strictCfg));

        // AUDIT_READ 允许 AUDIT_ADMIN；AUDIT_MODIFY 拒绝 AUDIT_ADMIN 与 SYS_ADMIN
        assertDoesNotThrow(() -> TriadComplianceService.enforceDomainBoundary(auditAdmin, TriadComplianceService.DOMAIN_AUDIT_READ, strictCfg));
        assertThrows(BusinessException.class, () -> TriadComplianceService.enforceDomainBoundary(auditAdmin, TriadComplianceService.DOMAIN_AUDIT_MODIFY, strictCfg));
        assertThrows(BusinessException.class, () -> TriadComplianceService.enforceDomainBoundary(sysAdmin, TriadComplianceService.DOMAIN_AUDIT_MODIFY, strictCfg));

        // DATA_QUERY：严格模式下拒绝 SYS_ADMIN 直接查询业务库，允许 DEV/DBA
        assertThrows(BusinessException.class, () -> TriadComplianceService.enforceDomainBoundary(sysAdmin, TriadComplianceService.DOMAIN_DATA_QUERY, strictCfg));
        assertDoesNotThrow(() -> TriadComplianceService.enforceDomainBoundary(devUser, TriadComplianceService.DOMAIN_DATA_QUERY, strictCfg));

        // 合规体检报告检出冲突账号
        ComplianceTriadConfigMapper cfgMapper = mock(ComplianceTriadConfigMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);
        StepUpVerificationLogMapper stepUpMapper = mock(StepUpVerificationLogMapper.class);

        when(cfgMapper.selectOne(any())).thenReturn(strictCfg);
        SysUser badCombo = SysUser.builder().id(9L).username("conflict_user").role("SYS_ADMIN,SEC_ADMIN").status(1).totpEnabled(0).build();
        when(userMapper.selectList(any())).thenReturn(List.of(sysAdmin, secAdmin, auditAdmin, badCombo));
        when(stepUpMapper.selectCount(any())).thenReturn(5L);

        TriadComplianceService svc = new TriadComplianceService(cfgMapper, userMapper, stepUpMapper, null);
        Map<String, Object> report = svc.buildComplianceReport();
        assertEquals(1, report.get("conflictCount"));
        assertEquals("NON_COMPLIANT", report.get("complianceStatus"));
        assertEquals(4, report.get("totalActiveUsers"));
    }

    // =========================================================================
    // 2. 高危操作二次身份核验 (Step-Up MFA)
    // =========================================================================

    @Test
    void stepUpMfaIssuesVerifiesAndRejectsWrongActionWrongUserAndExpiredTokens() {
        DbCredentialCrypto crypto = DbCredentialCrypto.forKey("P3TestMasterKeyAtLeast32BytesLong!!");
        SysUserMapper userMapper = mock(SysUserMapper.class);
        TotpService totpService = new TotpService(userMapper, crypto, objectMapper);

        String base32Secret = TotpService.generateBase32Secret(20);
        SysUser dba = SysUser.builder()
                .id(10L)
                .username("dba_chen")
                .role("DBA")
                .totpEnabled(1)
                .totpSecretCipher(crypto.encrypt(base32Secret))
                .status(1)
                .build();

        ComplianceTriadConfig cfg = ComplianceTriadConfig.builder()
                .tenantId("1")
                .triadEnabled(true)
                .strictMutualExclusion(true)
                .stepUpMfaEnabled(true)
                .stepUpTtlSeconds(300)
                .requireStepUpProdInstance(true)
                .requireStepUpSessionKill(true)
                .requireStepUpDangerousDdl(true)
                .requireStepUpMaskingRule(true)
                .requireStepUpExportDownload(true)
                .requireStepUpOpenapiKey(true)
                .allowPasswordFallback(true)
                .build();

        ComplianceTriadConfigMapper cfgMapper = mock(ComplianceTriadConfigMapper.class);
        StepUpVerificationLogMapper logMapper = mock(StepUpVerificationLogMapper.class);
        when(cfgMapper.selectOne(any())).thenReturn(cfg);

        TriadComplianceService triadService = new TriadComplianceService(cfgMapper, userMapper, logMapper, null);
        StepUpMfaService stepUpService = new StepUpMfaService(triadService, logMapper, totpService, passwordEncoder, null);

        // 1. 错误动态码拒绝签发
        assertThrows(BusinessException.class, () -> stepUpService.verifyAndIssueToken(
                dba, StepUpMfaService.ACTION_SESSION_KILL, "inst-99", "000000", null, "10.0.0.5"));

        // 2. 正确 TOTP 签发短期令牌
        long step = (System.currentTimeMillis() / 1000L) / 30L;
        String validCode = TotpService.generateCodeForStep(base32Secret, step);
        Map<String, Object> issued = stepUpService.verifyAndIssueToken(
                dba, StepUpMfaService.ACTION_SESSION_KILL, "inst-99", validCode, null, "10.0.0.5");

        String token = (String) issued.get("stepUpToken");
        assertNotNull(token);
        assertEquals("TOTP", issued.get("verifyMethod"));
        assertEquals(300, issued.get("ttlSeconds"));
        verify(logMapper, times(1)).insert(any(StepUpVerificationLog.class));

        // 3. 缺失请求头 -> 抛出 A0428
        BusinessException missingEx = assertThrows(BusinessException.class, () ->
                stepUpService.requireStepUpIfEnabled(dba, StepUpMfaService.ACTION_SESSION_KILL, "inst-99", null));
        assertEquals("A0428", missingEx.getCode());

        // 4. 正确用户 + 正确操作码 + 正确目标 -> 放行
        assertDoesNotThrow(() ->
                stepUpService.requireStepUpIfEnabled(dba, StepUpMfaService.ACTION_SESSION_KILL, "inst-99", token));

        // 5. 操作码不匹配（拿 SESSION_KILL 令牌去做 PROD_INSTANCE_CHANGE）-> 拒绝 A0428
        BusinessException wrongActionEx = assertThrows(BusinessException.class, () ->
                stepUpService.requireStepUpIfEnabled(dba, StepUpMfaService.ACTION_PROD_INSTANCE_CHANGE, "inst-99", token));
        assertEquals("A0428", wrongActionEx.getCode());

        // 6. 他人盗用令牌 -> 拒绝 A0428
        SysUser otherUser = SysUser.builder().id(11L).username("evil_user").role("DBA").status(1).build();
        BusinessException wrongUserEx = assertThrows(BusinessException.class, () ->
                stepUpService.requireStepUpIfEnabled(otherUser, StepUpMfaService.ACTION_SESSION_KILL, "inst-99", token));
        assertEquals("A0428", wrongUserEx.getCode());

        // 7. 令牌过期（清理内存缓存并模拟 DB 中已过期记录）-> 拒绝 A0428
        stepUpService.evictCachedToken(token);
        StepUpVerificationLog expiredRow = StepUpVerificationLog.builder()
                .tenantId("1")
                .tokenHash(StepUpMfaService.sha256Hex(token))
                .username("dba_chen")
                .actionCode(StepUpMfaService.ACTION_SESSION_KILL)
                .targetRef("inst-99")
                .verifyMethod("TOTP")
                .verifiedAt(new Date(System.currentTimeMillis() - 600_000L))
                .expiresAt(new Date(System.currentTimeMillis() - 10_000L))
                .usedCount(1)
                .build();
        when(logMapper.selectOne(any())).thenReturn(expiredRow);
        BusinessException expiredEx = assertThrows(BusinessException.class, () ->
                stepUpService.requireStepUpIfEnabled(dba, StepUpMfaService.ACTION_SESSION_KILL, "inst-99", token));
        assertEquals("A0428", expiredEx.getCode());

        // 8. 未绑定 2FA 用户走密码回退核验
        String hash = passwordEncoder.encode("StrongPass!2026");
        SysUser no2faUser = SysUser.builder()
                .id(12L).username("op_li").role("ADMIN").totpEnabled(0).passwordHash(hash).passwordCipher(hash).status(1).build();
        Map<String, Object> pwdIssued = stepUpService.verifyAndIssueToken(
                no2faUser, StepUpMfaService.ACTION_KMS_ROTATE, "kms-key-ring", null, "StrongPass!2026", "10.0.0.6");
        assertEquals("PASSWORD_FALLBACK", pwdIssued.get("verifyMethod"));
        assertDoesNotThrow(() -> stepUpService.requireStepUpIfEnabled(
                no2faUser, StepUpMfaService.ACTION_KMS_ROTATE, "kms-key-ring", (String) pwdIssued.get("stepUpToken")));
    }

    // =========================================================================
    // 3. SCIM 2.0 Bearer 鉴权与 Mover / Leaver 自动处置
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void scimBearerAuthAndMoverLeaverLifecycleAutomation() {
        ScimProvisioningConfigMapper cfgMapper = mock(ScimProvisioningConfigMapper.class);
        ScimLifecycleEventMapper eventMapper = mock(ScimLifecycleEventMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);
        QueryAccessRequestMapper qaMapper = mock(QueryAccessRequestMapper.class);
        OpenApiKeyMapper apiKeyMapper = mock(OpenApiKeyMapper.class);
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        JwtBlacklistService jwtBlacklistService = new JwtBlacklistService();
        TaskService taskService = mock(TaskService.class);

        String plainBearer = "scim_enterprise_super_secret_token_2026";
        ScimProvisioningConfig cfg = ScimProvisioningConfig.builder()
                .id(1L)
                .tenantId("1")
                .enabled(true)
                .bearerTokenHash(ScimLifecycleService.sha256Hex(plainBearer))
                .bearerTokenHint("scim_enter...2026")
                .autoFreezeMoverGrants(true)
                .autoRevokeLeaverSessions(true)
                .autoCancelLeaverScheduled(true)
                .fallbackHandoffManager("mgr_wang")
                .build();

        when(cfgMapper.selectAllEnabledIgnoreTenant()).thenReturn(List.of(cfg));
        when(cfgMapper.selectOne(any())).thenReturn(cfg);
        when(qaMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(2);
        when(apiKeyMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(3);
        when(ticketMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);

        TaskQuery mockQuery = mock(TaskQuery.class);
        Task mockTask = mock(Task.class);
        when(mockTask.getId()).thenReturn("task-9001");
        when(taskService.createTaskQuery()).thenReturn(mockQuery);
        when(mockQuery.taskAssignee("alice")).thenReturn(mockQuery);
        when(mockQuery.list()).thenReturn(List.of(mockTask));

        ScimLifecycleService scimService = new ScimLifecycleService(
                cfgMapper, eventMapper, userMapper, qaMapper, apiKeyMapper, ticketMapper,
                jwtBlacklistService, passwordEncoder, taskService, null, null, null);

        // 1. 恒定时间 Bearer 鉴权：合法令牌通过、错误令牌拒绝
        assertTrue(ScimLifecycleService.verifyBearerTokenConstantTime(plainBearer, cfg.getBearerTokenHash()));
        assertFalse(ScimLifecycleService.verifyBearerTokenConstantTime("wrong_token", cfg.getBearerTokenHash()));
        assertNotNull(scimService.authenticateScimBearer("Bearer " + plainBearer));
        BusinessException unauthEx = assertThrows(BusinessException.class,
                () -> scimService.authenticateScimBearer("Bearer wrong_token"));
        assertEquals("A0220", unauthEx.getCode());

        // 2. Mover (转岗) 处置：冻结临时查询授权 + 回收 DEV_LEAD 临时审批角色
        SysUser alice = SysUser.builder()
                .id(100L)
                .tenantId("1")
                .username("alice")
                .realName("Alice")
                .department("交易研发部")
                .resourceGroup("订单核心组")
                .role("DEV,DEV_LEAD")
                .status(1)
                .build();
        ScimLifecycleEvent moverEvt = scimService.handleMover(
                alice, "交易研发部", "风控合规部", "订单核心组", "风控分析组", "SCIM_IDP");
        assertEquals("MOVER", moverEvt.getEventType());
        assertEquals("风控合规部", alice.getDepartment());
        assertEquals("风控分析组", alice.getResourceGroup());
        assertEquals("DEV", alice.getRole(), "Temporary approver role DEV_LEAD must be stripped on Mover");
        assertTrue(moverEvt.getActionsTaken().contains("2条"));
        verify(qaMapper, times(1)).update(isNull(), any(UpdateWrapper.class));

        // 3. Leaver (离职) 处置：冻结账号 + JWT 黑名单吊销 + 吊销 OpenAPI Key + 终止定时工单 + 转交待办任务
        Date beforeRevoke = new Date(System.currentTimeMillis() - 5000L);
        ScimLifecycleEvent leaverEvt = scimService.handleLeaver(alice, "SCIM_IDP", null);
        assertEquals("LEAVER", leaverEvt.getEventType());
        assertEquals(0, alice.getStatus(), "Leaver account must be frozen (status=0)");
        assertTrue(jwtBlacklistService.isUserTokenRevoked(List.of("alice"), beforeRevoke, beforeRevoke.getTime()),
                "Leaver JWT tokens issued before offboarding must be revoked");
        verify(apiKeyMapper, times(1)).update(isNull(), any(UpdateWrapper.class));
        verify(ticketMapper, times(1)).update(isNull(), any(UpdateWrapper.class));
        verify(taskService, times(1)).setAssignee("task-9001", "mgr_wang");
        verify(eventMapper, times(2)).insert(any(ScimLifecycleEvent.class));
    }

    // =========================================================================
    // 4. KMS 版本化密钥环 (GCM:vN:) 与在线无感轮换
    // =========================================================================

    @Test
    void kmsKeyRingSupportsVersionedRotationAndLegacyDecryption() {
        DbCredentialCrypto masterCrypto = DbCredentialCrypto.forKey("P3KmsMasterKekSecretForUnitTests2026!!");
        KmsKeyRing keyRing = new KmsKeyRing(masterCrypto);

        // 0. 历史 v0 密文兼容解析
        String legacyCipher = masterCrypto.encrypt("legacy-db-secret-0");
        assertTrue(legacyCipher.startsWith("GCM:"));
        assertFalse(legacyCipher.startsWith("GCM:v"));
        assertEquals(OptionalInt.of(0), KmsKeyRing.extractVersion(legacyCipher));
        assertEquals("legacy-db-secret-0", keyRing.decryptVersioned(legacyCipher));

        // 1. 注册 v1 DEK 并加密
        byte[] dekV1 = KmsKeyRing.generateRandomDek256();
        keyRing.registerKeyVersion(1, dekV1, true);
        String v1Cipher = keyRing.encryptVersioned("prod-secret-v1");
        assertTrue(v1Cipher.startsWith("GCM:v1:"));
        assertEquals(OptionalInt.of(1), KmsKeyRing.extractVersion(v1Cipher));
        assertEquals("prod-secret-v1", keyRing.decryptVersioned(v1Cipher));

        // 2. 轮换至 v2 DEK（保留 v1 与 v0 向后解密能力）
        byte[] dekV2 = KmsKeyRing.generateRandomDek256();
        keyRing.registerKeyVersion(2, dekV2, true);
        String v2Cipher = keyRing.encryptVersioned("prod-secret-v2");
        assertTrue(v2Cipher.startsWith("GCM:v2:"));
        assertEquals(OptionalInt.of(2), KmsKeyRing.extractVersion(v2Cipher));
        assertEquals(2, keyRing.getActiveVersion());

        // v2、v1、legacy v0 三版本同时平滑解密
        assertEquals("prod-secret-v2", keyRing.decryptVersioned(v2Cipher));
        assertEquals("prod-secret-v1", keyRing.decryptVersioned(v1Cipher));
        assertEquals("legacy-db-secret-0", keyRing.decryptVersioned(legacyCipher));

        // 3. 端到端测试 KmsKeyRingService.rotateAndReencrypt 全库凭据重加密
        KmsKeyRing svcRing = new KmsKeyRing(masterCrypto);
        KmsKeyVersionMapper verMapper = mock(KmsKeyVersionMapper.class);
        KmsKeyRotationJobMapper jobMapper = mock(KmsKeyRotationJobMapper.class);
        DbInstanceMapper instMapper = mock(DbInstanceMapper.class);

        DbInstance prodDb = DbInstance.builder()
                .id(77L)
                .name("prod-core-mysql")
                .passwordCipher(legacyCipher)
                .build();
        when(instMapper.selectList(any())).thenReturn(List.of(prodDb));
        when(verMapper.selectOne(any())).thenReturn(null);

        KmsKeyRingService kmsService = new KmsKeyRingService(
                svcRing, masterCrypto, verMapper, jobMapper, instMapper, null, null, null);
        SysUser secAdmin = SysUser.builder().id(2L).username("sec_admin").role("SEC_ADMIN").build();

        Map<String, Object> rot1 = kmsService.rotateAndReencrypt(secAdmin, "季度合规轮换", null);
        assertEquals(1, rot1.get("newVersion"));
        assertTrue(prodDb.getPasswordCipher().startsWith("GCM:v1:"), "Instance password must be re-encrypted to v1");
        assertEquals("legacy-db-secret-0", svcRing.decryptVersioned(prodDb.getPasswordCipher()));

        // 验证持久化到 DB 的 DEK 已由主密钥 KEK 封装，且可正确解封还原
        ArgumentCaptor<KmsKeyVersion> kvCaptor = ArgumentCaptor.forClass(KmsKeyVersion.class);
        verify(verMapper, times(1)).insert(kvCaptor.capture());
        KmsKeyVersion savedV1 = kvCaptor.getValue();
        assertTrue(savedV1.getWrappedDek().startsWith("GCM:"), "Stored DEK must be KEK-wrapped");
        assertEquals(32, KmsKeyRing.unwrapDekWithMaster(savedV1.getWrappedDek(), masterCrypto).length);
        assertEquals(64, savedV1.getKeyFingerprint().length());

        // 再次轮换至 v2
        when(verMapper.selectOne(any())).thenReturn(savedV1);
        Map<String, Object> rot2 = kmsService.rotateAndReencrypt(secAdmin, "二次应急轮换", null);
        assertEquals(2, rot2.get("newVersion"));
        assertTrue(prodDb.getPasswordCipher().startsWith("GCM:v2:"), "Instance password must be re-encrypted to v2");
        assertEquals("legacy-db-secret-0", svcRing.decryptVersioned(prodDb.getPasswordCipher()));
    }

    // =========================================================================
    // 5. SIEM RFC 5424 CEF / JSON 格式化、非阻塞队列与 WORM 不可变归档
    // =========================================================================

    @Test
    void siemExporterFormatsCefJsonHandlesQueueBoundsAndWritesWormArchive(@TempDir Path tempDir) throws Exception {
        String longSql = "UPDATE orders SET note = 'a|b=c\\d\nline2' WHERE id = 1; " + "x".repeat(2500);
        SqlAuditLog record = new SqlAuditLog();
        record.setId(501L);
        record.setTenantId("1");
        record.setTicketId(888L);
        record.setExecutor("dba_zhao");
        record.setExecuteTime("2026-12-25T06:00:00Z");
        record.setStatus("FAILED");
        record.setCostTimeMs(142L);
        record.setExecuteSql(longSql);
        record.setHashVersion(2);
        record.setPreviousHash(AuditChainService.GENESIS_HASH);
        record.setCurrentHash("abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890");

        // 1. RFC 5424 + CEF 转义与优先级验证（facility=16, FAILED->syslog severity=3 => PRI=131, CEF severity=8）
        String cef = SiemAuditExporter.formatRfc5424Cef(record, 16);
        assertTrue(cef.startsWith("<131>1 2026-12-25T06:00:00Z pacer-server pacer - SQL_AUDIT - CEF:0|FWPT|Pacer|1.0|FAILED|SQL Execution Audit|8|"));
        assertTrue(cef.contains("suser=dba_zhao"));
        assertTrue(cef.contains("externalId=888"));
        assertTrue(cef.contains("rt=142"));
        assertTrue(cef.contains("cs1Label=hashVersion cs1=2"));
        assertTrue(cef.contains("a|b\\=c\\\\d\\nline2"), "CEF extension must escape '=', '\\\\' and '\\n'");
        assertFalse(cef.contains("\n"), "Syslog CEF line must not contain raw newlines");
        assertEquals("ERR\\|PIPE\\\\BS ", SiemAuditExporter.escapeCefHeader("ERR|PIPE\\BS\n"));

        // 2. JSON 信封格式与 SQL 2048 字符截断验证
        String json = SiemAuditExporter.formatJsonEvent(record, objectMapper);
        JsonNode node = objectMapper.readTree(json);
        assertEquals(2, node.path("hashVersion").asInt());
        assertEquals(AuditChainService.GENESIS_HASH, node.path("previousHash").asText());
        assertEquals(record.getCurrentHash(), node.path("currentHash").asText());
        assertEquals(888L, node.path("ticketId").asLong());
        assertEquals("dba_zhao", node.path("executor").asText());
        assertEquals("FAILED", node.path("status").asText());
        assertEquals(142L, node.path("costTimeMs").asLong());
        assertEquals(SiemAuditExporter.MAX_JSON_SQL_CHARS, node.path("executeSql").asText().length());

        // 3. 异步非阻塞队列容量与丢弃计数验证
        SiemExportConfigMapper cfgMapper = mock(SiemExportConfigMapper.class);
        SiemDeliveryLogMapper dlvMapper = mock(SiemDeliveryLogMapper.class);
        DbCredentialCrypto crypto = DbCredentialCrypto.forKey("P3SiemTestKeyAtLeast32BytesLong!!");
        OutboundUrlValidator urlValidator = new OutboundUrlValidator(false, false);

        SiemAuditExporter exporter = new SiemAuditExporter(
                cfgMapper, dlvMapper, urlValidator, crypto, objectMapper, null, null);
        exporter.setDataDir(tempDir.toString());

        for (int i = 0; i < SiemAuditExporter.QUEUE_CAPACITY; i++) {
            assertTrue(exporter.publishAsync(record));
        }
        assertEquals(SiemAuditExporter.QUEUE_CAPACITY, exporter.getQueueDepth());
        assertFalse(exporter.publishAsync(record), "Overflow offer must return false without blocking");
        assertEquals(1L, exporter.getDroppedCount());

        // 4. WORM 不可变归档连通性测试验证
        SiemExportConfig wormCfg = SiemExportConfig.builder()
                .tenantId("1")
                .enabled(true)
                .syslogEnabled(false)
                .webhookEnabled(false)
                .wormEnabled(true)
                .retentionDays(365)
                .build();
        when(cfgMapper.selectOne(any())).thenReturn(wormCfg);

        SysUser admin = SysUser.builder().id(1L).username("sec_admin").role("SEC_ADMIN").build();
        Map<String, Object> testRes = exporter.testDelivery(admin);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> targetResults = (List<Map<String, Object>>) testRes.get("results");
        assertEquals(1, targetResults.size());
        assertEquals("WORM", targetResults.get(0).get("targetType"));
        assertEquals(Boolean.TRUE, targetResults.get(0).get("success"));

        Path wormDir = tempDir.resolve("audit-worm");
        assertTrue(Files.isDirectory(wormDir));
        List<Path> jsonlFiles = Files.list(wormDir).filter(p -> p.toString().endsWith(".jsonl")).toList();
        assertEquals(1, jsonlFiles.size());
        String archivedLine = Files.readString(jsonlFiles.get(0), StandardCharsets.UTF_8).trim();
        JsonNode archivedNode = objectMapper.readTree(archivedLine);
        assertEquals(64, archivedNode.path("sha256").asText().length());
        assertEquals("TEST_PING", archivedNode.path("event").path("status").asText());
        assertEquals(365, archivedNode.path("retentionDays").asInt());
    }
}
