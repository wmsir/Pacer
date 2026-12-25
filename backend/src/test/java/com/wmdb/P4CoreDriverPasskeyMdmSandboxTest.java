package com.wmdb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.sandbox.JdbcSandboxWorkerMain;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.service.*;
import com.wmdb.service.DesktopGovernanceService.DesktopAuditEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * P4 核心安全与企业桥接单元测试：
 * 1. 非白名单外置 JDBC 驱动四眼安全审批（防自审、三员安全域隔离、指纹审批生效）
 * 2. 进程级驱动隔离沙箱环境变量密钥清洗与独立 Worker JSON 协议
 * 3. 纯 JDK 17 WebAuthn / Passkey 注册、真实 ECDSA P-256 / RS256 断言验签、篡改/重放拦截及与 StepUpMfaService 令牌互通
 * 4. 受控 Text-to-SQL（DDL-Only 零业务行出境、启发式降级、写语句与脱敏侧信道失败封闭拦截）
 * 5. 桌面端 MDM 管控策略、零凭据受管实例清单、端云审计同步与工单转发
 * 6. IM 互动审批卡片自动派发桥接（签发、防重发与异常隔离）
 */
class P4CoreDriverPasskeyMdmSandboxTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 1. 非白名单 JDBC 驱动四眼安全审批
    // =========================================================================

    @Test
    void driverFourEyesApprovalBlocksSelfApprovalAndAllowsDistinctSecAdmin() {
        DriverApprovalRequestMapper mapper = mock(DriverApprovalRequestMapper.class);
        AuditChainService auditChain = mock(AuditChainService.class);
        ComplianceTriadConfigMapper triadCfgMapper = mock(ComplianceTriadConfigMapper.class);

        ComplianceTriadConfig strictTriad = ComplianceTriadConfig.builder()
                .tenantId("1")
                .triadEnabled(true)
                .strictMutualExclusion(true)
                .build();
        when(triadCfgMapper.selectOne(any())).thenReturn(strictTriad);
        TriadComplianceService triadService = new TriadComplianceService(triadCfgMapper, mock(SysUserMapper.class), null, null);

        DriverFourEyesApprovalService service = new DriverFourEyesApprovalService(mapper, triadService, auditChain);

        String jarSha = "a1b2c3d4e5f60718293a4b5c6d7e8f90112233445566778899aabbccddeeff00";
        SysUser uploaderSysAdmin = SysUser.builder().id(1L).username("ops_zhang").role("SYS_ADMIN").status(1).build();
        SysUser uploaderAlsoSec = SysUser.builder().id(2L).username("sec_self").role("SEC_ADMIN").status(1).build();
        SysUser distinctSecAdmin = SysUser.builder().id(3L).username("sec_wang").role("SEC_ADMIN").status(1).build();
        SysUser devUser = SysUser.builder().id(4L).username("dev_zhao").role("DEV").status(1).build();

        // 审批前指纹不可信
        when(mapper.selectCount(any())).thenReturn(0L);
        assertFalse(service.isFourEyesApproved(jarSha));

        // 提交审批申请单
        when(mapper.selectOne(any())).thenReturn(null);
        doAnswer(inv -> {
            DriverApprovalRequest r = inv.getArgument(0);
            r.setId(101L);
            return 1;
        }).when(mapper).insert(any(DriverApprovalRequest.class));

        DriverApprovalRequest req = service.requestApproval(
                uploaderSysAdmin, "kingbase8-8.6.0.jar", jarSha, 4_194_304L, "信创业务库升级驱动");
        assertEquals(101L, req.getId());
        assertEquals(DriverFourEyesApprovalService.STATUS_PENDING, req.getStatus());
        assertEquals("ops_zhang", req.getUploaderUsername());
        verify(auditChain).appendAuditLog(eq(0L), eq("ops_zhang"), contains("kingbase8-8.6.0.jar"),
                eq(0L), eq("DRV_FOUR_EYES_REQ"), isNull());

        when(mapper.selectById(101L)).thenReturn(req);

        // 普通研发无权审批
        BusinessException noRoleEx = assertThrows(BusinessException.class,
                () -> service.approveRequest(101L, devUser, "approve"));
        assertEquals("A0301", noRoleEx.getCode());

        // 三员分立下 SYS_ADMIN 无权审批安全策略域（即使不是上传者）
        SysUser otherSysAdmin = SysUser.builder().id(5L).username("sys_other").role("SYS_ADMIN,ADMIN").status(1).build();
        BusinessException triadEx = assertThrows(BusinessException.class,
                () -> service.approveRequest(101L, otherSysAdmin, "try"));
        assertEquals("A0403", triadEx.getCode());

        // 申请人本人严禁自审自批（四眼隔离）
        DriverApprovalRequest selfReq = DriverApprovalRequest.builder()
                .id(102L)
                .tenantId("1")
                .jarFilename("custom-driver.jar")
                .sha256Hash(jarSha)
                .uploaderUsername("sec_self")
                .status(DriverFourEyesApprovalService.STATUS_PENDING)
                .build();
        when(mapper.selectById(102L)).thenReturn(selfReq);
        BusinessException selfEx = assertThrows(BusinessException.class,
                () -> service.approveRequest(102L, uploaderAlsoSec, "self approve"));
        assertEquals("A0403", selfEx.getCode());

        // 另一位安全保密员 SEC_ADMIN 审批通过 -> 状态变为 APPROVED 并记录 DRV_FOUR_EYES_OK
        DriverApprovalRequest approved = service.approveRequest(101L, distinctSecAdmin, "已线下核验官方安装包摘要");
        assertEquals(DriverFourEyesApprovalService.STATUS_APPROVED, approved.getStatus());
        assertEquals("sec_wang", approved.getApproverUsername());
        assertNotNull(approved.getApprovedAt());
        verify(mapper).updateById(approved);
        verify(auditChain).appendAuditLog(eq(0L), eq("sec_wang"), contains("reqId=101"),
                eq(0L), eq("DRV_FOUR_EYES_OK"), isNull());

        // 审批后 isFourEyesApproved 返回 true
        when(mapper.selectCount(any())).thenReturn(1L);
        assertTrue(service.isFourEyesApproved(jarSha.toUpperCase(Locale.ROOT)));
    }

    // =========================================================================
    // 2. 进程级驱动隔离沙箱环境变量脱敏清洗与独立 Worker JSON 协议
    // =========================================================================

    @Test
    void sandboxExecutorStripsAllSensitiveEnvironmentVariablesAndWorkerParsesJson() {
        Map<String, String> dirtyEnv = new LinkedHashMap<>();
        dirtyEnv.put("PATH", "/usr/local/bin:/usr/bin");
        dirtyEnv.put("JAVA_HOME", "/opt/jdk-17");
        dirtyEnv.put("LANG", "zh_CN.UTF-8");
        dirtyEnv.put("TZ", "Asia/Shanghai");
        // 必须彻底剥离的宿主核心密钥与凭据
        dirtyEnv.put("WMDB_DB_AES_KEY", "super-master-aes-key-32bytes");
        dirtyEnv.put("WMDB_JWT_SECRET", "jwt-signing-secret");
        dirtyEnv.put("WMDB_RSA_PRIVATE_KEY", "-----BEGIN PRIVATE KEY-----");
        dirtyEnv.put("WMDB_SM2_PRIVATE_KEY", "sm2-priv-hex");
        dirtyEnv.put("MINIO_ACCESS_KEY", "minioadmin");
        dirtyEnv.put("MINIO_SECRET_KEY", "miniosecret");
        dirtyEnv.put("REDIS_PASSWORD", "redis-pwd");
        dirtyEnv.put("REDIS_HOST", "10.0.0.8");
        dirtyEnv.put("WMDB_SCIM_BEARER_TOKEN", "scim-token");
        dirtyEnv.put("WMDB_IM_CALLBACK_SECRET", "im-secret");
        dirtyEnv.put("CUSTOM_API_KEY", "sk-123456");
        dirtyEnv.put("SPRING_DATASOURCE_PASSWORD", "db-root-pwd");
        dirtyEnv.put("SOME_ACCESS_TOKEN", "tok-999");

        Map<String, String> sanitized = JdbcDriverSandboxExecutor.buildSanitizedEnvironment(dirtyEnv);

        assertEquals("/usr/local/bin:/usr/bin", sanitized.get("PATH"));
        assertEquals("/opt/jdk-17", sanitized.get("JAVA_HOME"));
        assertEquals("zh_CN.UTF-8", sanitized.get("LANG"));
        assertEquals("Asia/Shanghai", sanitized.get("TZ"));
        assertEquals(4, sanitized.size(), "All 13 sensitive environment variables must be stripped");

        assertFalse(sanitized.containsKey("WMDB_DB_AES_KEY"));
        assertFalse(sanitized.containsKey("WMDB_JWT_SECRET"));
        assertFalse(sanitized.containsKey("WMDB_RSA_PRIVATE_KEY"));
        assertFalse(sanitized.containsKey("WMDB_SM2_PRIVATE_KEY"));
        assertFalse(sanitized.containsKey("MINIO_ACCESS_KEY"));
        assertFalse(sanitized.containsKey("MINIO_SECRET_KEY"));
        assertFalse(sanitized.containsKey("REDIS_PASSWORD"));
        assertFalse(sanitized.containsKey("WMDB_SCIM_BEARER_TOKEN"));
        assertFalse(sanitized.containsKey("WMDB_IM_CALLBACK_SECRET"));
        assertFalse(sanitized.containsKey("CUSTOM_API_KEY"));
        assertFalse(sanitized.containsKey("SPRING_DATASOURCE_PASSWORD"));

        JdbcDriverSandboxExecutor executor = new JdbcDriverSandboxExecutor(objectMapper);
        Map<String, Object> status = executor.getSandboxStatus();
        assertEquals(false, status.get("sandboxWorkerEnabled"));
        assertNotNull(status.get("javaBin"));
        assertEquals(256, status.get("maxHeapMb"));
        assertTrue(((Integer) status.get("isolatedEnvKeysStripped")) >= 0);

        // 验证纯 JDK 17 Worker 零依赖 JSON 编解码往返
        String rawReq = "{\"driverClass\":\"com.example.Drv\",\"jdbcUrl\":\"jdbc:mysql://127.0.0.1:3306/app\","
                + "\"password\":\"p\\\"w\\\\d\\n1\",\"maxRows\":50,\"timeoutSec\":12,\"readOnly\":true}";
        Map<String, Object> parsed = JdbcSandboxWorkerMain.parseJsonObject(rawReq);
        assertEquals("com.example.Drv", parsed.get("driverClass"));
        assertEquals("p\"w\\d\n1", parsed.get("password"));
        assertEquals(50L, ((Number) parsed.get("maxRows")).longValue());
        assertEquals(true, parsed.get("readOnly"));
        String serialized = JdbcSandboxWorkerMain.toJson(parsed);
        assertEquals(parsed, JdbcSandboxWorkerMain.parseJsonObject(serialized));
    }

    // =========================================================================
    // 3. WebAuthn / Passkey 真实 ECDSA P-256 注册、断言验签、防篡改/防重放与 Step-Up 互通
    // =========================================================================

    @Test
    void webAuthnPasskeyEcdsaP256RegistrationAssertionAndStepUpCompatibility() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = kpg.generateKeyPair();

        UserPasskeyCredentialMapper passkeyMapper = mock(UserPasskeyCredentialMapper.class);
        StepUpVerificationLogMapper stepUpLogMapper = mock(StepUpVerificationLogMapper.class);
        ComplianceTriadConfigMapper triadCfgMapper = mock(ComplianceTriadConfigMapper.class);
        AuditChainService auditChain = mock(AuditChainService.class);

        ComplianceTriadConfig triadCfg = ComplianceTriadConfig.builder()
                .tenantId("1")
                .triadEnabled(true)
                .strictMutualExclusion(true)
                .stepUpMfaEnabled(true)
                .stepUpTtlSeconds(300)
                .requireStepUpProdInstance(true)
                .requireStepUpSessionKill(true)
                .build();
        when(triadCfgMapper.selectOne(any())).thenReturn(triadCfg);

        TriadComplianceService triadService = new TriadComplianceService(triadCfgMapper, mock(SysUserMapper.class), stepUpLogMapper, null);
        WebAuthnPasskeyService passkeyService = new WebAuthnPasskeyService(
                passkeyMapper, stepUpLogMapper, triadService, objectMapper, auditChain);
        StepUpMfaService stepUpMfaService = new StepUpMfaService(
                triadService, stepUpLogMapper, null, passwordEncoder, null);

        SysUser dba = SysUser.builder().id(20L).username("dba_lin").realName("林工").role("DBA").status(1).build();
        String rpId = "pacer.example.com";
        String origin = "https://pacer.example.com";
        String credId = "cred-p256-yubikey-001";

        // 1. 发起注册挑战
        when(passkeyMapper.selectList(any())).thenReturn(Collections.emptyList());
        Map<String, Object> regOpts = passkeyService.beginRegistration(dba, rpId, origin);
        String regChallenge = (String) regOpts.get("challenge");
        assertNotNull(regChallenge);
        assertTrue(regChallenge.length() >= 40);

        // 2. 构造真实 clientDataJSON + authenticatorData (signCount=1, UP=1) 并完成注册
        byte[] regClientDataBytes = buildClientDataJsonBytes("webauthn.create", regChallenge, origin);
        byte[] regAuthData = buildAuthenticatorData(rpId, (byte) 0x05, 1L);
        String spkiB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());

        when(passkeyMapper.selectOne(any())).thenReturn(null);
        doAnswer(inv -> {
            UserPasskeyCredential c = inv.getArgument(0);
            c.setId(501L);
            return 1;
        }).when(passkeyMapper).insert(any(UserPasskeyCredential.class));

        UserPasskeyCredential savedCred = passkeyService.finishRegistration(
                dba,
                credId,
                spkiB64,
                "ES256",
                Base64.getUrlEncoder().withoutPadding().encodeToString(regClientDataBytes),
                Base64.getUrlEncoder().withoutPadding().encodeToString(regAuthData),
                "YubiKey 5C NFC",
                "usb,nfc"
        );
        assertEquals(501L, savedCred.getId());
        assertEquals("ES256", savedCred.getAlgorithm());
        assertEquals(1L, savedCred.getSignCount());
        verify(auditChain).appendAuditLog(eq(0L), eq("dba_lin"), contains(credId), eq(0L), eq("PASSKEY_REGISTERED"), isNull());

        // 3. 发起高危操作 Step-Up 断言挑战并执行真实 ECDSA P-256 签名核验 (signCount=2)
        when(passkeyMapper.selectList(any())).thenReturn(List.of(savedCred));
        when(passkeyMapper.selectOne(any())).thenReturn(savedCred);

        Map<String, Object> assertOpts = passkeyService.beginStepUpAssertion(
                dba, StepUpMfaService.ACTION_PROD_INSTANCE_CHANGE, "inst-42", rpId, origin);
        String assertChallenge = (String) assertOpts.get("challenge");

        byte[] assertClientDataBytes = buildClientDataJsonBytes("webauthn.get", assertChallenge, origin);
        byte[] assertAuthData = buildAuthenticatorData(rpId, (byte) 0x05, 2L);
        byte[] validSig = signWebAuthnPayload(kp.getPrivate(), "SHA256withECDSA", assertAuthData, assertClientDataBytes);

        ArgumentCaptor<StepUpVerificationLog> logCaptor = ArgumentCaptor.forClass(StepUpVerificationLog.class);

        Map<String, Object> verified = passkeyService.verifyStepUpAssertion(
                dba,
                credId,
                Base64.getUrlEncoder().withoutPadding().encodeToString(assertClientDataBytes),
                Base64.getUrlEncoder().withoutPadding().encodeToString(assertAuthData),
                Base64.getUrlEncoder().withoutPadding().encodeToString(validSig),
                StepUpMfaService.ACTION_PROD_INSTANCE_CHANGE,
                "inst-42",
                "10.10.1.88"
        );

        String stepUpToken = (String) verified.get("stepUpToken");
        assertNotNull(stepUpToken);
        assertEquals("PASSKEY", verified.get("verifyMethod"));
        assertEquals(2L, verified.get("signCount"));
        assertEquals(2L, savedCred.getSignCount());
        verify(stepUpLogMapper, times(1)).insert(logCaptor.capture());

        StepUpVerificationLog persistedStepUp = logCaptor.getValue();
        assertEquals(StepUpMfaService.sha256Hex(stepUpToken), persistedStepUp.getTokenHash());
        assertEquals("PASSKEY", persistedStepUp.getVerifyMethod());

        // 4. 验证签发的 X-Pacer-Step-Up 令牌与 StepUpMfaService 100% 互通
        when(stepUpLogMapper.selectOne(any())).thenReturn(persistedStepUp);
        assertDoesNotThrow(() -> stepUpMfaService.requireStepUpIfEnabled(
                dba, StepUpMfaService.ACTION_PROD_INSTANCE_CHANGE, "inst-42", stepUpToken));

        // 错用操作码 -> StepUpMfaService 拒绝 A0428
        BusinessException wrongAction = assertThrows(BusinessException.class, () ->
                stepUpMfaService.requireStepUpIfEnabled(dba, StepUpMfaService.ACTION_SESSION_KILL, "inst-42", stepUpToken));
        assertEquals("A0428", wrongAction.getCode());

        // 5. 篡改签名 1 字节 -> 强制拒绝 A0403
        Map<String, Object> tamperOpts = passkeyService.beginStepUpAssertion(
                dba, StepUpMfaService.ACTION_PROD_INSTANCE_CHANGE, "inst-42", rpId, origin);
        byte[] tamperClientBytes = buildClientDataJsonBytes("webauthn.get", (String) tamperOpts.get("challenge"), origin);
        byte[] tamperAuthData = buildAuthenticatorData(rpId, (byte) 0x05, 3L);
        byte[] tamperedSig = signWebAuthnPayload(kp.getPrivate(), "SHA256withECDSA", tamperAuthData, tamperClientBytes);
        tamperedSig[tamperedSig.length - 1] ^= 0xFF;

        BusinessException tamperEx = assertThrows(BusinessException.class, () -> passkeyService.verifyStepUpAssertion(
                dba,
                credId,
                Base64.getUrlEncoder().withoutPadding().encodeToString(tamperClientBytes),
                Base64.getUrlEncoder().withoutPadding().encodeToString(tamperAuthData),
                Base64.getUrlEncoder().withoutPadding().encodeToString(tamperedSig),
                StepUpMfaService.ACTION_PROD_INSTANCE_CHANGE,
                "inst-42",
                "10.10.1.88"
        ));
        assertEquals("A0403", tamperEx.getCode());
        assertEquals(2L, savedCred.getSignCount(), "Failed signature must not advance signCount");

        // 6. 重放/回退 signCount (incoming=2 <= stored=2) -> 防克隆拦截 A0403
        Map<String, Object> replayOpts = passkeyService.beginStepUpAssertion(
                dba, StepUpMfaService.ACTION_PROD_INSTANCE_CHANGE, "inst-42", rpId, origin);
        byte[] replayClientBytes = buildClientDataJsonBytes("webauthn.get", (String) replayOpts.get("challenge"), origin);
        byte[] replayAuthData = buildAuthenticatorData(rpId, (byte) 0x05, 2L);
        byte[] replaySig = signWebAuthnPayload(kp.getPrivate(), "SHA256withECDSA", replayAuthData, replayClientBytes);

        BusinessException replayEx = assertThrows(BusinessException.class, () -> passkeyService.verifyStepUpAssertion(
                dba,
                credId,
                Base64.getUrlEncoder().withoutPadding().encodeToString(replayClientBytes),
                Base64.getUrlEncoder().withoutPadding().encodeToString(replayAuthData),
                Base64.getUrlEncoder().withoutPadding().encodeToString(replaySig),
                StepUpMfaService.ACTION_PROD_INSTANCE_CHANGE,
                "inst-42",
                "10.10.1.88"
        ));
        assertEquals("A0403", replayEx.getCode());
    }

    // =========================================================================
    // 4. 受控 Text-to-SQL：DDL-Only 提示构造 + 写语句与脱敏侧信道失败封闭拦截
    // =========================================================================

    @Test
    void textToSqlEnforcesDdlOnlyPromptAndRejectsNonSelectAndMaskingSideChannel() {
        DbInstanceService dbInstService = mock(DbInstanceService.class);
        DataMaskingRuleService maskingRuleService = mock(DataMaskingRuleService.class);
        OutboundUrlValidator urlValidator = mock(OutboundUrlValidator.class);
        AiConfigService aiConfigService = mock(AiConfigService.class);

        SysUser dev = SysUser.builder().id(30L).username("dev_zhou").role("DEV").status(1).build();
        DbInstance inst = DbInstance.builder().id(7L).name("shop-mysql").dbType("mysql").databaseName("shop").env("PROD").build();
        when(dbInstService.requireInstanceAccess(7L, dev)).thenReturn(inst);
        when(dbInstService.getTableColumns(7L, "shop", "users")).thenReturn(List.of(
                Map.of("columnName", "id", "columnType", "BIGINT", "columnComment", "主键"),
                Map.of("columnName", "username", "columnType", "VARCHAR(64)", "columnComment", "用户名"),
                Map.of("columnName", "phone", "columnType", "VARCHAR(20)", "columnComment", "手机号"),
                Map.of("columnName", "created_at", "columnType", "DATETIME", "columnComment", "创建时间")
        ));

        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(7L)
                .dbName("shop")
                .tableName("users")
                .columnName("phone")
                .ruleType("PHONE")
                .status(1)
                .build();
        when(maskingRuleService.listActiveRulesForInstance(7L)).thenReturn(List.of(phoneRule));

        // 1. 验证 DDL-Only 上下文仅含结构元数据与敏感列提示，不含业务数据
        String ddlCtx = TextToSqlService.buildDdlOnlyPromptContext(
                "mysql", "shop",
                Map.of("users", dbInstService.getTableColumns(7L, "shop", "users")),
                Collections.emptyMap(),
                List.of("users.phone"));
        assertTrue(ddlCtx.contains("SCHEMA_METADATA_ONLY (ZERO_BUSINESS_ROWS)"));
        assertTrue(ddlCtx.contains("CREATE TABLE users"));
        assertTrue(ddlCtx.contains("users.phone"));

        // 2. 未配置 API Key -> 自动切换 HEURISTIC_FALLBACK 并通过双校验
        AiModelConfigDTO.ProviderDetail unconfiguredProvider = AiModelConfigDTO.ProviderDetail.builder()
                .providerId("deepseek")
                .endpoint("https://api.deepseek.com/chat/completions")
                .model("deepseek-chat")
                .apiKey("")
                .build();
        when(aiConfigService.getActiveProviderDetail()).thenReturn(unconfiguredProvider);

        TextToSqlService fallbackSvc = new TextToSqlService(
                aiConfigService, urlValidator, dbInstService, maskingRuleService, objectMapper, null);
        Map<String, Object> fallbackRes = fallbackSvc.generateReadOnlySql(
                dev, 7L, "shop", List.of("users"), "查看最新 20 条用户记录");
        assertEquals(TextToSqlService.MODE_HEURISTIC_FALLBACK, fallbackRes.get("mode"));
        assertEquals(true, fallbackRes.get("ddlOnlyEnforced"));
        assertEquals(true, fallbackRes.get("readOnlyVerified"));
        assertEquals(true, fallbackRes.get("maskingSideChannelPassed"));
        String genSql = String.valueOf(fallbackRes.get("sql"));
        assertTrue(genSql.toUpperCase(Locale.ROOT).startsWith("SELECT "));
        assertTrue(genSql.contains("LIMIT 20"));

        // 3. 已配置 AI 模型，但模型返回非只读 DELETE 语句 -> 失败封闭拦截 A0403
        AiModelConfigDTO.ProviderDetail configuredProvider = AiModelConfigDTO.ProviderDetail.builder()
                .providerId("deepseek")
                .endpoint("https://api.deepseek.com/chat/completions")
                .model("deepseek-chat")
                .apiKey("sk-test-valid-key-123456")
                .build();
        when(aiConfigService.getActiveProviderDetail()).thenReturn(configuredProvider);
        when(urlValidator.validateLlmEndpoint(anyString(), anyString())).thenReturn(null);

        TextToSqlService maliciousDeleteSvc = new TextToSqlService(
                aiConfigService, urlValidator, dbInstService, maskingRuleService, objectMapper, null) {
            @Override
            protected String invokeLlmHttp(AiModelConfigDTO.ProviderDetail provider, String systemPrompt, String userPrompt) {
                return "{\"sql\":\"DELETE FROM users WHERE id = 1\",\"explanation\":\"删除用户\"}";
            }
        };
        BusinessException delEx = assertThrows(BusinessException.class, () ->
                maliciousDeleteSvc.generateReadOnlySql(dev, 7L, "shop", List.of("users"), "删除测试账号"));
        assertEquals("A0403", delEx.getCode());

        // 4. 模型返回针对脱敏列 phone 的 LIKE 前缀侧信道猜解 SQL -> 失败封闭拦截 A0403
        TextToSqlService sideChannelSvc = new TextToSqlService(
                aiConfigService, urlValidator, dbInstService, maskingRuleService, objectMapper, null) {
            @Override
            protected String invokeLlmHttp(AiModelConfigDTO.ProviderDetail provider, String systemPrompt, String userPrompt) {
                return "{\"sql\":\"SELECT id, username FROM users WHERE phone LIKE '138%' LIMIT 10\",\"explanation\":\"按号段查询\"}";
            }
        };
        BusinessException scEx = assertThrows(BusinessException.class, () ->
                sideChannelSvc.generateReadOnlySql(dev, 7L, "shop", List.of("users"), "查138开头手机号用户"));
        assertEquals("A0403", scEx.getCode());

        // 5. 模型返回合法只读 SQL -> 通过校验并返回 AI_MODEL
        TextToSqlService safeAiSvc = new TextToSqlService(
                aiConfigService, urlValidator, dbInstService, maskingRuleService, objectMapper, null) {
            @Override
            protected String invokeLlmHttp(AiModelConfigDTO.ProviderDetail provider, String systemPrompt, String userPrompt) {
                return "{\"sql\":\"SELECT id, username, created_at FROM users WHERE username = 'alice' LIMIT 10\",\"explanation\":\"按用户名精确检索\"}";
            }
        };
        Map<String, Object> aiRes = safeAiSvc.generateReadOnlySql(dev, 7L, "shop", List.of("users"), "查 alice 信息");
        assertEquals(TextToSqlService.MODE_AI_MODEL, aiRes.get("mode"));
        assertEquals(true, aiRes.get("readOnlyVerified"));
        assertEquals(true, aiRes.get("maskingSideChannelPassed"));
    }

    // =========================================================================
    // 5. 桌面端 MDM 策略、零凭据实例剥离、审计上云与变更转发工单
    // =========================================================================

    @Test
    void desktopGovernanceManagesMdmPolicyStripsCredentialsAndSyncsAudits() throws Exception {
        DesktopMdmPolicyMapper mdmMapper = mock(DesktopMdmPolicyMapper.class);
        DbInstanceService dbInstService = mock(DbInstanceService.class);
        SqlQueryService sqlQueryService = mock(SqlQueryService.class);
        TicketService ticketService = mock(TicketService.class);
        AuditChainService auditChain = mock(AuditChainService.class);

        DesktopGovernanceService svc = new DesktopGovernanceService(
                mdmMapper, dbInstService, sqlQueryService, ticketService, auditChain, null, null);

        // 1. 默认 MDM 策略
        when(mdmMapper.selectOne(any())).thenReturn(null);
        DesktopMdmPolicy def = svc.getEffectivePolicy();
        assertEquals(true, def.getAllowDirectConnections());
        assertEquals(true, def.getAllowLocalUnwatermarkedExport());
        assertEquals(false, def.getAllowLocalMcpManaged());
        assertEquals(false, def.getEnforceManagedGateway());
        assertEquals(900, def.getVaultLockTimeoutSec());
        assertEquals(true, def.getSyncDesktopAuditToServer());

        // 2. 更新 MDM 策略（锁定超时下限钳制为 60 秒）
        SysUser secAdmin = SysUser.builder().id(1L).username("sec_admin").role("SEC_ADMIN").status(1).build();
        DesktopMdmPolicy patch = DesktopMdmPolicy.builder()
                .allowDirectConnections(false)
                .allowLocalUnwatermarkedExport(false)
                .enforceManagedGateway(true)
                .allowLocalMcpManaged(true)
                .vaultLockTimeoutSec(15)
                .build();
        DesktopMdmPolicy saved = svc.updatePolicy(secAdmin, patch);
        assertEquals(false, saved.getAllowDirectConnections());
        assertEquals(false, saved.getAllowLocalUnwatermarkedExport());
        assertEquals(true, saved.getEnforceManagedGateway());
        assertEquals(true, saved.getAllowLocalMcpManaged());
        assertEquals(60, saved.getVaultLockTimeoutSec(), "Vault lock timeout must clamp to >= 60s");
        verify(mdmMapper, times(1)).insert(any(DesktopMdmPolicy.class));
        verify(auditChain).appendAuditLog(eq(0L), eq("sec_admin"), contains("enforceGateway=true"),
                eq(0L), eq("MDM_POLICY_UPDATE"), isNull());

        // 3. 零凭据受管实例清单：即使 ADMIN 也绝不返回密码密文、账号、主机、端口或 JDBC URL
        DbInstance rawProd = DbInstance.builder()
                .id(88L)
                .tenantId("1")
                .name("core-prod-mysql")
                .dbType("mysql")
                .host("10.20.30.40")
                .port(3306)
                .databaseName("core_orders")
                .jdbcUrl("jdbc:mysql://10.20.30.40:3306/core_orders")
                .readOnlyJdbcUrl("jdbc:mysql://10.20.30.41:3306/core_orders")
                .username("root_super")
                .passwordCipher("GCM:v1:encrypted_secret_blob")
                .env("PROD")
                .status("APPROVED")
                .build();
        when(dbInstService.listInstancesForUser(secAdmin)).thenReturn(List.of(rawProd));

        List<Map<String, Object>> managed = svc.listManagedInstances(secAdmin);
        assertEquals(1, managed.size());
        Map<String, Object> item = managed.get(0);
        assertEquals(88L, item.get("id"));
        assertEquals("core-prod-mysql", item.get("name"));
        assertEquals(true, item.get("managedGatewayOnly"));
        assertFalse(item.containsKey("passwordCipher"));
        assertFalse(item.containsKey("jdbcUrl"));
        assertFalse(item.containsKey("readOnlyJdbcUrl"));
        assertFalse(item.containsKey("username"));
        assertFalse(item.containsKey("host"));
        assertFalse(item.containsKey("port"));

        // 4. 桌面端审计批量上云（DESKTOP: 前缀 + 状态长度 <= 20 字符）
        SysUser dev = SysUser.builder().id(5L).username("alice").role("DEV").status(1).build();
        List<DesktopAuditEntry> batch = List.of(
                DesktopAuditEntry.builder()
                        .localId("evt-1").connectionName("prod-ro").env("PROD").dialect("mysql")
                        .sqlRedacted("SELECT id FROM orders LIMIT 10").actionCategory("DQL")
                        .policyDecision("ALLOW").durationMs(42L).rowCount(10L).status("SUCCESS").tsMs(1700000001000L).build(),
                DesktopAuditEntry.builder()
                        .localId("evt-2").connectionName("prod-rw").env("PROD").dialect("mysql")
                        .sqlRedacted("DROP TABLE orders").actionCategory("DDL")
                        .policyDecision("DENY").durationMs(2L).rowCount(0L).status("BLOCKED")
                        .errorRedacted("高危 DDL 被本地策略拦截").tsMs(1700000002000L).build()
        );
        Map<String, Object> syncRes = svc.syncDesktopAuditEntries(dev, batch);
        assertEquals(2, syncRes.get("syncedCount"));
        assertEquals(0, syncRes.get("failedCount"));
        assertEquals(1700000002000L, syncRes.get("latestSyncedTsMs"));
        assertEquals("DESKTOP:alice", syncRes.get("executor"));
        verify(auditChain).appendAuditLog(eq(0L), eq("DESKTOP:alice"), contains("localId=evt-1"),
                eq(42L), eq("DESKTOP_OK"), isNull());
        verify(auditChain).appendAuditLog(eq(0L), eq("DESKTOP:alice"), contains("localId=evt-2"),
                eq(2L), eq("DESKTOP_DENIED"), eq("高危 DDL 被本地策略拦截"));

        // 5. 生产变更一键转发为平台正式审批工单
        when(dbInstService.requireInstanceAccess(88L, dev)).thenReturn(rawProd);
        SqlTicket fakeTicket = new SqlTicket();
        fakeTicket.setId(202612250001L);
        fakeTicket.setBusinessKey("bk-desktop-001");
        fakeTicket.setStatus("AUDITING");
        when(ticketService.submitTicket(eq("alice"), eq(88L), eq("core_orders"), eq("DDL"),
                contains("[桌面端转发]"), anyString(), isNull(), isNull(), anyString(), isNull()))
                .thenReturn(fakeTicket);

        Map<String, Object> fwd = svc.forwardChangeToTicket(
                dev, 88L, "core_orders", "ALTER TABLE orders ADD COLUMN memo VARCHAR(64)",
                "ALTER TABLE orders DROP COLUMN memo", "DDL", "新增备注列");
        assertEquals("202612250001", fwd.get("ticketId"));
        assertEquals("bk-desktop-001", fwd.get("businessKey"));
        assertEquals("AUDITING", fwd.get("status"));
        assertTrue(String.valueOf(fwd.get("ticketUrl")).endsWith("/ticket/202612250001"));
    }

    // =========================================================================
    // 6. IM 互动审批卡片自动派发桥接
    // =========================================================================

    @Test
    void imApprovalCardBridgeDispatchesOnlyForSubmittedOrAuditingAndNeverThrows() {
        NotificationConfigService cfgSvc = mock(NotificationConfigService.class);
        OutboundUrlValidator urlValidator = mock(OutboundUrlValidator.class);
        SqlTicketDetailMapper detailMapper = mock(SqlTicketDetailMapper.class);

        ImInteractiveCardService cardService = new ImInteractiveCardService(
                mock(SqlTicketMapper.class), mock(SysUserMapper.class), mock(DbInstanceMapper.class), null);
        cardService.setConfiguredCallbackSecret("p4-im-callback-secret-key");
        cardService.setPublicBaseUrl("https://pacer.example.com");

        NotificationConfigDTO cfg = NotificationConfigDTO.builder()
                .dingtalk(NotificationConfigDTO.DingtalkConfig.builder()
                        .enabled(true)
                        .webhookUrl("https://oapi.dingtalk.com/robot/send?access_token=demo")
                        .secret("SECdemoSecret")
                        .build())
                .feishu(NotificationConfigDTO.FeishuConfig.builder()
                        .enabled(true)
                        .webhookUrl("https://open.feishu.cn/open-apis/bot/v2/hook/demo")
                        .secret("feishuSecret")
                        .build())
                .wechat(NotificationConfigDTO.WechatConfig.builder()
                        .enabled(true)
                        .mode("WEBHOOK")
                        .webhookUrl("https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=demo")
                        .build())
                .build();
        when(cfgSvc.getRawConfig()).thenReturn(cfg);
        doNothing().when(urlValidator).validateOrThrow(anyString());

        SqlTicket ticket = new SqlTicket();
        ticket.setId(9001L);
        ticket.setDbName("orders");
        ticket.setApplicantName("张三");
        ticket.setRiskLevel("MEDIUM");
        ticket.setType("DML");

        SqlTicketDetail detail = new SqlTicketDetail();
        detail.setTicketId(9001L);
        detail.setSqlText("UPDATE orders SET status = 'CLOSED' WHERE id = 100");
        detail.setAffectRowsEstimate(1);
        when(detailMapper.selectOne(any())).thenReturn(detail);

        List<String> postedUrls = new ArrayList<>();
        List<String> postedBodies = new ArrayList<>();

        ImApprovalCardBridge bridge = new ImApprovalCardBridge(
                cardService, cfgSvc, urlValidator, detailMapper, objectMapper) {
            @Override
            protected HttpPostResult postJson(String targetUrl, String jsonBody) {
                postedUrls.add(targetUrl);
                postedBodies.add(jsonBody);
                return new HttpPostResult(200, "{\"errcode\":0,\"code\":0}");
            }
        };

        // EXECUTED 状态不派发互动审批卡片
        assertFalse(bridge.dispatchInteractiveApprovalCards(ticket, "EXECUTED"));
        assertTrue(postedUrls.isEmpty());

        // AUDITING 状态向三大协同通道派发互动卡片
        assertTrue(bridge.dispatchInteractiveApprovalCards(ticket, "AUDITING"));
        assertEquals(3, postedUrls.size());
        assertTrue(postedUrls.get(0).contains("timestamp=") && postedUrls.get(0).contains("sign="));
        assertTrue(postedBodies.get(0).contains("\"actionCard\""));
        assertTrue(postedBodies.get(1).contains("\"interactive\"") && postedBodies.get(1).contains("\"sign\""));
        assertTrue(postedBodies.get(2).contains("\"template_card\""));
        verify(urlValidator, times(3)).validateOrThrow(anyString());

        // 网络异常绝不向调用方抛出
        ImApprovalCardBridge failingBridge = new ImApprovalCardBridge(
                cardService, cfgSvc, urlValidator, detailMapper, objectMapper) {
            @Override
            protected HttpPostResult postJson(String targetUrl, String jsonBody) throws IOException {
                throw new IOException("connection reset");
            }
        };
        assertDoesNotThrow(() -> assertFalse(failingBridge.dispatchInteractiveApprovalCards(ticket, "SUBMITTED")));
    }

    // =========================================================================
    // 辅助密码学构造方法
    // =========================================================================

    private static byte[] buildClientDataJsonBytes(String type, String challenge, String origin) {
        String json = "{\"type\":\"" + type + "\",\"challenge\":\"" + challenge + "\",\"origin\":\"" + origin + "\"}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] buildAuthenticatorData(String rpId, byte flags, long signCount) throws Exception {
        byte[] rpHash = MessageDigest.getInstance("SHA-256").digest(rpId.getBytes(StandardCharsets.UTF_8));
        ByteBuffer buf = ByteBuffer.allocate(37);
        buf.put(rpHash);
        buf.put(flags);
        buf.putInt((int) signCount);
        return buf.array();
    }

    private static byte[] signWebAuthnPayload(PrivateKey privateKey, String jcaAlg,
                                              byte[] authData, byte[] clientDataJsonBytes) throws Exception {
        byte[] clientHash = MessageDigest.getInstance("SHA-256").digest(clientDataJsonBytes);
        byte[] signed = new byte[authData.length + clientHash.length];
        System.arraycopy(authData, 0, signed, 0, authData.length);
        System.arraycopy(clientHash, 0, signed, authData.length, clientHash.length);

        Signature sig = Signature.getInstance(jcaAlg);
        sig.initSign(privateKey);
        sig.update(signed);
        return sig.sign();
    }
}
