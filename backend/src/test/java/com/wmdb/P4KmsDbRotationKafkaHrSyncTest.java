package com.wmdb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.ExternalKmsProviderService;
import com.wmdb.security.KmsKeyRing;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.service.*;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.SaslConfigs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * P4 企业级安全基建与外部集成综合单元测试：
 * 1. ExternalKmsProviderService：国密 HSM 本地 SM4/SM3 信封闭环、AWS SigV4 &amp; Aliyun RPC 签名确定性、SSRF 拦截与密文防序列化
 * 2. DbAccountRotationService：多方言改密/临时子账号 SQL 生成与转义、验活前置保护、临时租约签发/吊销/过期自动回收
 * 3. SiemKafkaPublisher：禁用零连接安全、PLAINTEXT/SASL_SSL 属性构造、异步投递指标与资源释放
 * 4. HrDirectorySyncService：飞书 Challenge &amp; SHA-256 验签、钉钉 HMAC-SHA256、企微 SHA-1、Leaver/Mover 调度与 LDAP/AD 增量对账
 */
class P4KmsDbRotationKafkaHrSyncTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 1. 外部 KMS / Vault / Aliyun / AWS / 国密 HSM 适配器测试
    // =========================================================================

    @Test
    void externalKmsGmHsmRoundtripAndSignaturesAndSsrfValidation() throws Exception {
        DbCredentialCrypto crypto = DbCredentialCrypto.forKey("P4KmsExtTestMasterKey32BytesLong!!");
        OutboundUrlValidator urlValidator = new OutboundUrlValidator(false, false);
        KmsExternalProviderConfigMapper cfgMapper = mock(KmsExternalProviderConfigMapper.class);
        AuditChainService auditChainService = mock(AuditChainService.class);

        KmsExternalProviderConfig gmCfg = KmsExternalProviderConfig.builder()
                .id(1L)
                .tenantId("1")
                .activeProvider(ExternalKmsProviderService.PROVIDER_GM_HSM)
                .keyIdOrPath("gm-hsm-prod-key-01")
                .authTokenCipher(crypto.encrypt("hsm-hardware-pin-2026"))
                .tlsVerify(true)
                .build();
        when(cfgMapper.selectOne(any())).thenReturn(gmCfg);

        ExternalKmsProviderService kmsExt = new ExternalKmsProviderService(
                cfgMapper, crypto, urlValidator, objectMapper, auditChainService);

        // 1. 国密 HSM 本地 SM4+SM3 硬件派生信封封装/解封闭环验证
        byte[] dek = KmsKeyRing.generateRandomDek256();
        String wrapped = kmsExt.wrapDek(dek, "gm-hsm-prod-key-01");
        assertTrue(wrapped.startsWith("GMHSM:SM4:"));
        byte[] unwrapped = kmsExt.unwrapDek(wrapped, "gm-hsm-prod-key-01");
        assertArrayEquals(dek, unwrapped);

        // 篡改密文必须触发 SM3 MAC 完整性拦截
        String tampered = wrapped.substring(0, wrapped.length() - 2)
                + (wrapped.endsWith("00") ? "ff" : "00");
        assertThrows(BusinessException.class, () -> kmsExt.unwrapDek(tampered, "gm-hsm-prod-key-01"));

        // 2. testProvider 端到端闭环自测
        SysUser secAdmin = SysUser.builder().id(1L).username("sec_admin").role("SEC_ADMIN").build();
        Map<String, Object> testRes = kmsExt.testProvider(secAdmin);
        assertEquals(ExternalKmsProviderService.PROVIDER_GM_HSM, testRes.get("provider"));
        assertEquals(Boolean.TRUE, testRes.get("verified"));
        assertTrue(((Number) testRes.get("latencyMs")).longValue() >= 0L);

        // 3. AWS SigV4 签名确定性校验
        Instant fixedTs = Instant.parse("2026-12-25T08:30:00Z");
        URI awsUri = URI.create("https://kms.us-east-1.amazonaws.com/");
        String awsPayload = "{\"KeyId\":\"arn:aws:kms:us-east-1:123456789012:key/demo\",\"Plaintext\":\"AAAA\"}";
        Map<String, String> sig1 = ExternalKmsProviderService.signAwsSigV4(
                "POST", awsUri, "us-east-1", "kms", "TrentService.Encrypt",
                awsPayload, "AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", fixedTs);
        Map<String, String> sig2 = ExternalKmsProviderService.signAwsSigV4(
                "POST", awsUri, "us-east-1", "kms", "TrentService.Encrypt",
                awsPayload, "AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", fixedTs);
        assertEquals(sig1.get("Authorization"), sig2.get("Authorization"));
        assertTrue(sig1.get("Authorization").startsWith("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20261225/us-east-1/kms/aws4_request,"));
        assertEquals("20261225T083000Z", sig1.get("X-Amz-Date"));
        assertEquals("TrentService.Encrypt", sig1.get("X-Amz-Target"));

        // 4. Aliyun KMS RPC HMAC-SHA1 规范签名确定性校验
        Map<String, String> aliParams = new LinkedHashMap<>();
        aliParams.put("Action", "Encrypt");
        aliParams.put("Version", "2016-01-20");
        aliParams.put("Format", "JSON");
        aliParams.put("AccessKeyId", "LTAI5tDemoKeyId");
        aliParams.put("SignatureMethod", "HMAC-SHA1");
        aliParams.put("SignatureVersion", "1.0");
        aliParams.put("SignatureNonce", "fixed-nonce-001");
        aliParams.put("Timestamp", "2026-12-25T08:30:00Z");
        aliParams.put("KeyId", "alias/pacer-kek");
        aliParams.put("Plaintext", "QUFBQQ==");
        String aliSig1 = ExternalKmsProviderService.buildAliyunCanonicalSignature("POST", aliParams, "DemoAliSecret123");
        String aliSig2 = ExternalKmsProviderService.buildAliyunCanonicalSignature("POST", aliParams, "DemoAliSecret123");
        assertEquals(aliSig1, aliSig2);
        assertFalse(aliSig1.isBlank());
        String aliSigDiff = ExternalKmsProviderService.buildAliyunCanonicalSignature("POST", aliParams, "OtherSecret999");
        assertNotEquals(aliSig1, aliSigDiff);

        // 5. SSRF URL 拦截验证（阻断云元数据与回环地址）
        Map<String, Object> ssrfReq = new LinkedHashMap<>();
        ssrfReq.put("activeProvider", ExternalKmsProviderService.PROVIDER_HASHICORP_VAULT);
        ssrfReq.put("endpointUrl", "http://169.254.169.254/latest/meta-data");
        BusinessException ssrfEx = assertThrows(BusinessException.class, () -> kmsExt.updateConfig(secAdmin, ssrfReq));
        assertEquals("A0403", ssrfEx.getCode());

        Map<String, Object> loopbackReq = Map.of(
                "activeProvider", ExternalKmsProviderService.PROVIDER_HASHICORP_VAULT,
                "endpointUrl", "https://127.0.0.1:8200"
        );
        BusinessException loopbackEx = assertThrows(BusinessException.class, () -> kmsExt.updateConfig(secAdmin, loopbackReq));
        assertEquals("A0403", loopbackEx.getCode());

        // 6. 校验 @JsonProperty(WRITE_ONLY) 防止所有密文字段被序列化泄漏
        String serializedKms = objectMapper.writeValueAsString(gmCfg);
        assertFalse(serializedKms.contains("authTokenCipher"));
        assertFalse(serializedKms.contains("accessSecretCipher"));
    }

    // =========================================================================
    // 2. 纳管库账号密码轮换与动态临时子账号测试
    // =========================================================================

    @Test
    void dbAccountRotationDialectSqlEscapingAndRotationAndLeaseLifecycle() throws Exception {
        // 1. 多方言改密 SQL 生成与引号/注入防护校验
        assertEquals(
                "ALTER USER 'app_rw'@'10.0.%' IDENTIFIED BY 'P''ss!2026'",
                DbAccountRotationService.buildAlterPasswordSql("mysql", "app_rw", "10.0.%", "P'ss!2026"));
        assertEquals(
                "ALTER USER 'tidb_op'@'%' IDENTIFIED BY 'Strong#99'",
                DbAccountRotationService.buildAlterPasswordSql("tidb", "tidb_op", null, "Strong#99"));
        assertEquals(
                "ALTER ROLE \"pg_writer\" WITH PASSWORD 'P''ss!2026'",
                DbAccountRotationService.buildAlterPasswordSql("postgresql", "pg_writer", "%", "P'ss!2026"));
        assertEquals(
                "ALTER ROLE \"og_user\" WITH PASSWORD 'SafePass!1'",
                DbAccountRotationService.buildAlterPasswordSql("opengauss", "og_user", "%", "SafePass!1"));
        assertEquals(
                "ALTER USER \"ora_app\" IDENTIFIED BY \"SafePass2026!\"",
                DbAccountRotationService.buildAlterPasswordSql("oracle", "ora_app", "%", "SafePass2026!"));
        assertEquals(
                "ALTER LOGIN [sql_app] WITH PASSWORD = 'P''ss!2026'",
                DbAccountRotationService.buildAlterPasswordSql("sqlserver", "sql_app", "%", "P'ss!2026"));

        // 拒绝 SQL 注入标识符与 Oracle 密码双引号
        assertThrows(BusinessException.class, () ->
                DbAccountRotationService.buildAlterPasswordSql("mysql", "root'; DROP TABLE t;--", "%", "Valid123!"));
        assertThrows(BusinessException.class, () ->
                DbAccountRotationService.buildAlterPasswordSql("oracle", "ora_app", "%", "Bad\"Quote123"));

        // 2. 动态临时子账号建号/删号 SQL 验证
        List<String> mysqlCreate = DbAccountRotationService.buildCreateEphemeralUserSql("mysql", "pacer_tmp_abcd1234", "TmpPwd!99", "orders_db");
        assertEquals(2, mysqlCreate.size());
        assertTrue(mysqlCreate.get(0).startsWith("CREATE USER 'pacer_tmp_abcd1234'@'%' IDENTIFIED BY 'TmpPwd!99'"));
        assertTrue(mysqlCreate.get(1).contains("GRANT SELECT, INSERT, UPDATE, DELETE ON `orders_db`.* TO 'pacer_tmp_abcd1234'@'%'"));
        assertEquals(List.of("DROP USER IF EXISTS 'pacer_tmp_abcd1234'@'%'"),
                DbAccountRotationService.buildDropEphemeralUserSql("mysql", "pacer_tmp_abcd1234"));

        List<String> pgDrop = DbAccountRotationService.buildDropEphemeralUserSql("postgresql", "pacer_tmp_11223344");
        assertEquals(2, pgDrop.size());
        assertEquals("DROP ROLE IF EXISTS \"pacer_tmp_11223344\"", pgDrop.get(1));

        // 3. 完整密码轮换流程（改密 -> 新密码验活 -> 更新密文并驱逐连接池 -> 写审计）
        DbCredentialCrypto crypto = DbCredentialCrypto.forKey("P4DbRotationMasterKey32BytesLong!!");
        DbAccountRotationPolicyMapper policyMapper = mock(DbAccountRotationPolicyMapper.class);
        DbEphemeralCredentialLeaseMapper leaseMapper = mock(DbEphemeralCredentialLeaseMapper.class);
        DbInstanceMapper instMapper = mock(DbInstanceMapper.class);
        TargetDataSourceManager dsManager = mock(TargetDataSourceManager.class);
        AuditChainService auditChainService = mock(AuditChainService.class);

        String originalCipher = crypto.encrypt("OldPassword!2025");
        DbInstance inst = DbInstance.builder()
                .id(42L)
                .tenantId("1")
                .name("prod-order-mysql")
                .dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.0.1.5:3306/orders")
                .username("pacer_admin")
                .passwordCipher(originalCipher)
                .databaseName("orders")
                .build();
        DbAccountRotationPolicy policy = DbAccountRotationPolicy.builder()
                .id(7L)
                .tenantId("1")
                .instanceId(42L)
                .targetUsername("pacer_admin")
                .targetHost("%")
                .rotationIntervalDays(30)
                .enabled(true)
                .build();

        when(policyMapper.selectById(7L)).thenReturn(policy);
        when(instMapper.selectById(42L)).thenReturn(inst);

        Connection adminConn = mock(Connection.class);
        Statement adminStmt = mock(Statement.class);
        when(adminConn.createStatement()).thenReturn(adminStmt);
        when(dsManager.getConnection(eq(inst), anyString(), eq("pacer_admin"), anyString())).thenReturn(adminConn);

        Connection verifyConn = mock(Connection.class);
        when(verifyConn.isValid(anyInt())).thenReturn(true);
        TargetDataSourceManager.DirectTestConnection directTestConn =
                new TargetDataSourceManager.DirectTestConnection(verifyConn, null);
        when(dsManager.openDirectTestConnection(eq("mysql"), anyString(), eq("pacer_admin"), anyString(), anyInt()))
                .thenReturn(directTestConn);

        DbAccountRotationService rotService = new DbAccountRotationService(
                policyMapper, leaseMapper, instMapper, dsManager, crypto, null, null, objectMapper, auditChainService);
        SysUser dba = SysUser.builder().id(5L).username("dba_li").role("DBA").build();

        Map<String, Object> rotRes = rotService.rotateAccountNow(7L, dba);
        assertEquals("SUCCESS", rotRes.get("status"));
        assertEquals(Boolean.TRUE, rotRes.get("instanceCredentialSynced"));
        assertNotEquals(originalCipher, inst.getPasswordCipher(), "Password cipher must be rotated after verification");
        verify(instMapper, times(1)).updateById(inst);
        verify(dsManager, times(1)).evictInstance(42L);
        verify(auditChainService, times(1)).appendAuditLog(eq(0L), eq("dba_li"), anyString(), eq(0L), eq("DB_PWD_ROTATED"), isNull());

        // 4. 验活失败时严禁覆写原实例 passwordCipher
        String savedCipherAfterRot = inst.getPasswordCipher();
        when(verifyConn.isValid(anyInt())).thenReturn(false);
        assertThrows(BusinessException.class, () -> rotService.rotateAccountNow(7L, dba));
        assertEquals(savedCipherAfterRot, inst.getPasswordCipher(), "Failed verification must NEVER overwrite instance cipher");
        assertEquals("FAILED", policy.getLastStatus());

        // 5. 动态临时子账号签发 -> 吊销 -> 过期自动清理生命周期
        doAnswer(inv -> {
            DbEphemeralCredentialLease l = inv.getArgument(0);
            l.setId(901L);
            return 1;
        }).when(leaseMapper).insert(any(DbEphemeralCredentialLease.class));

        Map<String, Object> issued = rotService.issueEphemeralLease(88L, 42L, "orders", 30, null, dba);
        assertEquals(901L, issued.get("leaseId"));
        String ephemUser = (String) issued.get("ephemeralUsername");
        assertTrue(ephemUser.startsWith("pacer_tmp_"));
        assertEquals(DbAccountRotationService.LEASE_SOURCE_DIRECT_DB, issued.get("leaseSource"));
        assertNotNull(issued.get("oneTimePassword"));

        DbEphemeralCredentialLease activeLease = DbEphemeralCredentialLease.builder()
                .id(901L)
                .tenantId("1")
                .instanceId(42L)
                .dbName("orders")
                .ephemeralUsername(ephemUser)
                .leaseSource(DbAccountRotationService.LEASE_SOURCE_DIRECT_DB)
                .status(DbAccountRotationService.LEASE_STATUS_ACTIVE)
                .expiresAt(new Date(System.currentTimeMillis() - 60_000L))
                .build();
        when(leaseMapper.selectExpiredActiveLeasesIgnoreTenant(any())).thenReturn(List.of(activeLease));

        rotService.cleanupExpiredLeases();
        assertEquals(DbAccountRotationService.LEASE_STATUS_EXPIRED, activeLease.getStatus());
        assertNotNull(activeLease.getRevokedAt());
        verify(leaseMapper, times(1)).updateById(activeLease);
    }

    // =========================================================================
    // 3. SIEM Kafka 实时发布器测试（禁用安全 + 属性构造 + 计数指标）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void siemKafkaPublisherDisabledNoOpPropertiesAndAsyncCounters() throws Exception {
        DbCredentialCrypto crypto = DbCredentialCrypto.forKey("P4KafkaTestMasterKey32BytesLong!!");
        SiemKafkaConfigMapper cfgMapper = mock(SiemKafkaConfigMapper.class);
        SiemKafkaPublisher publisher = new SiemKafkaPublisher(cfgMapper, crypto, objectMapper, null);

        AtomicInteger factoryCalls = new AtomicInteger(0);
        Producer<String, String> mockProducer = mock(Producer.class);
        publisher.setProducerFactory(props -> {
            factoryCalls.incrementAndGet();
            return mockProducer;
        });

        SqlAuditLog rec = new SqlAuditLog();
        rec.setId(100L);
        rec.setTenantId("1");
        rec.setTicketId(55L);
        rec.setStatus("SUCCESS");

        // 1. 禁用状态下绝不连接或创建 Producer
        SiemKafkaConfig disabledCfg = SiemKafkaConfig.builder()
                .tenantId("1")
                .enabled(false)
                .bootstrapServers("kafka.internal:9092")
                .topic("pacer-audit-events")
                .securityProtocol("PLAINTEXT")
                .acks("all")
                .build();
        when(cfgMapper.selectByTenantIgnoreInterceptor("1")).thenReturn(disabledCfg);
        assertFalse(publisher.publishAsync(rec, "{\"event\":\"noop\"}"));
        assertEquals(0, factoryCalls.get());
        assertEquals(0, publisher.getActiveProducerCount());

        // 2. 属性构造校验：PLAINTEXT vs SASL_SSL (SCRAM-SHA-256)
        Properties plainProps = SiemKafkaPublisher.buildKafkaProperties(disabledCfg, null);
        assertEquals("kafka.internal:9092", plainProps.getProperty(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG));
        assertEquals("PLAINTEXT", plainProps.getProperty(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG));
        assertNull(plainProps.getProperty(SaslConfigs.SASL_JAAS_CONFIG));

        SiemKafkaConfig saslCfg = SiemKafkaConfig.builder()
                .tenantId("1")
                .enabled(true)
                .bootstrapServers("broker1.corp:9093,broker2.corp:9093")
                .topic("soc-audit-stream")
                .securityProtocol("SASL_SSL")
                .saslMechanism("SCRAM-SHA-256")
                .saslUsername("pacer_siem")
                .saslPasswordCipher(crypto.encrypt("SaslSecret\"Pass"))
                .acks("all")
                .build();
        Properties saslProps = SiemKafkaPublisher.buildKafkaProperties(saslCfg, "SaslSecret\"Pass");
        assertEquals("SASL_SSL", saslProps.getProperty(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG));
        assertEquals("SCRAM-SHA-256", saslProps.getProperty(SaslConfigs.SASL_MECHANISM));
        assertTrue(saslProps.getProperty(SaslConfigs.SASL_JAAS_CONFIG).contains("ScramLoginModule"));
        assertTrue(saslProps.getProperty(SaslConfigs.SASL_JAAS_CONFIG).contains("SaslSecret\\\"Pass"));

        // 3. 启用后异步投递并验证成功/失败指标与 @PreDestroy 关闭
        when(cfgMapper.selectByTenantIgnoreInterceptor("1")).thenReturn(saslCfg);
        when(mockProducer.send(any(ProducerRecord.class), any(Callback.class))).thenAnswer(inv -> {
            Callback cb = inv.getArgument(1);
            RecordMetadata md = new RecordMetadata(new TopicPartition("soc-audit-stream", 0), 0L, 10, 0L, 0, 0);
            cb.onCompletion(md, null);
            return CompletableFuture.completedFuture(md);
        });

        assertTrue(publisher.publishAsync(rec, "{\"auditLogId\":100}"));
        assertEquals(1, factoryCalls.get());
        assertEquals(1, publisher.getActiveProducerCount());
        assertEquals(1L, publisher.getSentCount());
        assertEquals(0L, publisher.getFailedCount());

        // 模拟 Broker 回调失败
        when(mockProducer.send(any(ProducerRecord.class), any(Callback.class))).thenAnswer(inv -> {
            Callback cb = inv.getArgument(1);
            cb.onCompletion(null, new RuntimeException("Broker disconnected"));
            return CompletableFuture.completedFuture(null);
        });
        assertTrue(publisher.publishAsync(rec, "{\"auditLogId\":101}"));
        assertEquals(1L, publisher.getFailedCount());
        assertTrue(publisher.getLastError().contains("Broker disconnected"));

        // 序列化校验：saslPasswordCipher 绝不暴露
        String cfgJson = objectMapper.writeValueAsString(saslCfg);
        assertFalse(cfgJson.contains("saslPasswordCipher"));

        publisher.closeAllProducers();
        assertEquals(0, publisher.getActiveProducerCount());
        verify(mockProducer, times(1)).close(any());
    }

    // =========================================================================
    // 4. HR 通讯录原生 Webhook 与 LDAP/AD 增量同步测试
    // =========================================================================

    @Test
    void hrDirectoryWebhooksAndLdapReconciliationDispatchLeaverAndMover() {
        DbCredentialCrypto crypto = DbCredentialCrypto.forKey("P4HrSyncMasterKeyAtLeast32Bytes!!");
        HrDirectorySyncConfigMapper cfgMapper = mock(HrDirectorySyncConfigMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);
        ScimLifecycleService scimService = mock(ScimLifecycleService.class);
        AuditChainService auditChainService = mock(AuditChainService.class);

        String feishuEncKey = "feishu-enc-key-2026";
        String feishuToken = "feishu-verify-token-2026";
        String dingSecret = "SEC_dingtalk_hr_secret_2026";
        String wecomToken = "wecomHrToken2026";

        HrDirectorySyncConfig hrCfg = HrDirectorySyncConfig.builder()
                .id(1L)
                .tenantId("1")
                .enabled(true)
                .ldapSyncEnabled(true)
                .ldapSyncIntervalMinutes(30)
                .feishuWebhookEnabled(true)
                .feishuEncryptKeyCipher(crypto.encrypt(feishuEncKey))
                .feishuVerifyTokenHash(HrDirectorySyncService.sha256Hex(feishuToken))
                .dingtalkWebhookEnabled(true)
                .dingtalkSecretCipher(crypto.encrypt(dingSecret))
                .wecomWebhookEnabled(true)
                .wecomTokenHash(crypto.encrypt(wecomToken))
                .build();
        when(cfgMapper.selectAllEnabledIgnoreTenant()).thenReturn(List.of(hrCfg));

        SysUser alice = SysUser.builder()
                .id(201L)
                .tenantId("1")
                .username("alice")
                .feishu("ou_alice_001")
                .dingtalk("ding_alice_001")
                .workWechat("ww_alice_001")
                .department("订单研发部")
                .resourceGroup("订单核心组")
                .status(1)
                .authSource("LDAP")
                .externalId("uid=alice,ou=people,dc=corp,dc=com")
                .build();
        when(userMapper.selectOne(any())).thenReturn(alice);
        when(scimService.handleLeaver(any(), anyString(), any()))
                .thenReturn(ScimLifecycleEvent.builder().eventType("LEAVER").actionsTaken("冻结账号").build());
        when(scimService.handleMover(any(), any(), any(), any(), any(), anyString()))
                .thenReturn(ScimLifecycleEvent.builder().eventType("MOVER").actionsTaken("冻结原授权").build());

        HrDirectorySyncService hrService = new HrDirectorySyncService(
                cfgMapper, userMapper, crypto, null, objectMapper, scimService, auditChainService);

        // 1. 飞书 url_verification 挑战握手（恒定时间 Token 校验）
        String challengeBody = "{\"type\":\"url_verification\",\"challenge\":\"ch_998877\",\"token\":\"" + feishuToken + "\"}";
        Map<String, Object> chRes = hrService.handleWebhook("feishu", challengeBody, Map.of(), Map.of());
        assertEquals("ch_998877", chRes.get("challenge"));
        assertEquals(Boolean.TRUE, chRes.get("_rawChallenge"));

        // 飞书错误 Token 必须拒绝
        String badChallengeBody = "{\"type\":\"url_verification\",\"challenge\":\"ch_bad\",\"token\":\"wrong_token\"}";
        assertThrows(BusinessException.class, () ->
                hrService.handleWebhook("feishu", badChallengeBody, Map.of(), Map.of()));

        // 2. 飞书 SHA-256 签名校验 + 离职事件 contact.user.deleted_v3 -> handleLeaver
        String feishuLeaveBody = "{\"header\":{\"event_type\":\"contact.user.deleted_v3\"},\"event\":{\"object\":{\"open_id\":\"ou_alice_001\"}}}";
        String fsTs = String.valueOf(System.currentTimeMillis() / 1000L);
        String fsNonce = "nonce_abc";
        String fsSig = HrDirectorySyncService.computeFeishuSignature(fsTs, fsNonce, feishuEncKey, feishuLeaveBody);
        Map<String, Object> fsRes = hrService.handleWebhook("feishu", feishuLeaveBody,
                Map.of("X-Lark-Request-Timestamp", fsTs, "X-Lark-Request-Nonce", fsNonce, "X-Lark-Signature", fsSig),
                Map.of());
        assertEquals("LEAVER", fsRes.get("action"));
        assertEquals(1, fsRes.get("processedCount"));
        verify(scimService, times(1)).handleLeaver(eq(alice), eq("hr_webhook:feishu"), isNull());

        // 3. 钉钉 HMAC-SHA256 签名校验 + 转岗事件 user_modify_org -> handleMover
        String dtTs = String.valueOf(System.currentTimeMillis());
        String dtSign = HrDirectorySyncService.computeDingTalkSignature(dtTs, dingSecret);
        assertTrue(HrDirectorySyncService.verifyDingTalkSignature(dtTs, dingSecret, dtSign));
        assertFalse(HrDirectorySyncService.verifyDingTalkSignature(dtTs, dingSecret, "forged-sign"));

        String dtMoverBody = "{\"EventType\":\"user_modify_org\",\"UserId\":[\"ding_alice_001\"],\"department\":\"风控合规部\"}";
        Map<String, Object> dtRes = hrService.handleWebhook("dingtalk", dtMoverBody,
                Map.of("timestamp", dtTs, "sign", dtSign), Map.of());
        assertEquals("MOVER", dtRes.get("action"));
        assertEquals(1, dtRes.get("processedCount"));
        verify(scimService, times(1)).handleMover(
                eq(alice), eq("订单研发部"), eq("风控合规部"), eq("订单核心组"), eq("订单核心组"), eq("hr_webhook:dingtalk"));

        // 4. 企业微信 SHA-1 握手校验与 XML delete_user 回调
        String wcTs = String.valueOf(System.currentTimeMillis() / 1000L);
        String wcNonce = "wc_nonce_1";
        String wcSig = HrDirectorySyncService.computeWeComSignature(wecomToken, wcTs, wcNonce);
        assertEquals("echo_ok_123", hrService.verifyWeComUrlHandshake(wcSig, wcTs, wcNonce, "echo_ok_123"));

        String wcLeaveXml = "<xml><ChangeType><![CDATA[delete_user]]></ChangeType><UserID><![CDATA[ww_alice_001]]></UserID></xml>";
        Map<String, Object> wcRes = hrService.handleWebhook("wecom", wcLeaveXml, Map.of(),
                Map.of("msg_signature", wcSig, "timestamp", wcTs, "nonce", wcNonce));
        assertEquals("LEAVER", wcRes.get("action"));
        verify(scimService, times(1)).handleLeaver(eq(alice), eq("hr_webhook:wecom"), isNull());

        // 5. LDAP/AD 增量对账：AD 0x0002 禁用位 + 已删除 DN 触发 Leaver，部门变动触发 Mover
        SysUser bobDisabled = SysUser.builder().id(202L).username("bob").department("研发部").status(1)
                .authSource("LDAP").externalId("uid=bob,dc=corp,dc=com").build();
        SysUser carolDeleted = SysUser.builder().id(203L).username("carol").department("运维部").status(1)
                .authSource("LDAP").externalId("uid=carol,dc=corp,dc=com").build();
        SysUser daveMoved = SysUser.builder().id(204L).username("dave").department("交易研发部").resourceGroup("交易组").status(1)
                .authSource("LDAP").externalId("uid=dave,dc=corp,dc=com").build();

        HrDirectorySyncService.LdapDirectoryEntry bobEntry = new HrDirectorySyncService.LdapDirectoryEntry(
                "uid=bob,dc=corp,dc=com", "bob", "Bob", "bob@corp.com", "研发部", 514); // 512 + 0x0002 disabled
        HrDirectorySyncService.LdapDirectoryEntry daveEntry = new HrDirectorySyncService.LdapDirectoryEntry(
                "uid=dave,dc=corp,dc=com", "dave", "Dave", "dave@corp.com", "安全审计部", 512); // active

        Map<String, HrDirectorySyncService.LdapDirectoryEntry> byUser = Map.of("bob", bobEntry, "dave", daveEntry);
        Map<String, HrDirectorySyncService.LdapDirectoryEntry> byDn = Map.of(
                "uid=bob,dc=corp,dc=com", bobEntry,
                "uid=dave,dc=corp,dc=com", daveEntry);

        Map<String, Object> ldapReport = hrService.reconcileLdapSnapshot(
                List.of(bobDisabled, carolDeleted, daveMoved), byUser, byDn, "admin");
        assertEquals(2, ldapReport.get("leaversProcessed"));
        assertEquals(1, ldapReport.get("moversProcessed"));
        verify(scimService, times(1)).handleLeaver(eq(bobDisabled), eq("ldap_sync:admin"), isNull());
        verify(scimService, times(1)).handleLeaver(eq(carolDeleted), eq("ldap_sync:admin"), isNull());
        verify(scimService, times(1)).handleMover(
                eq(daveMoved), eq("交易研发部"), eq("安全审计部"), eq("交易组"), eq("交易组"), eq("ldap_sync:admin"));
    }
}
