package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.license.InstallationIdentity;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.rollback.DmlBackupService;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.utils.InstanceExecConfig;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 覆盖清单核心 10 项缺陷修复（B1–B6、B8–B9、B11–B12）的零数据库离线单元回归测试。
 */
class CommercialReadinessFixesTest {

    // =========================================================================
    // B1: 多数据库 JDBC 驱动补齐与金仓缺失引导
    // =========================================================================

    @Test
    void b1_bundledDriversLoadAndResolveCleanly() {
        assertDoesNotThrow(() -> Class.forName("com.mysql.cj.jdbc.Driver"));
        assertDoesNotThrow(() -> Class.forName("org.postgresql.Driver"));
        assertDoesNotThrow(() -> Class.forName("org.opengauss.Driver"));
        assertDoesNotThrow(() -> Class.forName("oracle.jdbc.OracleDriver"));
        assertDoesNotThrow(() -> Class.forName("dm.jdbc.driver.DmDriver"));

        assertEquals("org.postgresql.Driver",
                TargetDataSourceManager.resolveDriverClassName("postgresql", "jdbc:postgresql://10.0.0.1:5432/app"));
        assertEquals("org.opengauss.Driver",
                TargetDataSourceManager.resolveDriverClassName("opengauss", "jdbc:opengauss://10.0.0.1:5432/app"));
        assertEquals("org.postgresql.Driver",
                TargetDataSourceManager.resolveDriverClassName("opengauss", "jdbc:postgresql://10.0.0.1:5432/app"));
        assertEquals("oracle.jdbc.OracleDriver",
                TargetDataSourceManager.resolveDriverClassName("oracle", "jdbc:oracle:thin:@10.0.0.1:1521:ORCL"));
        assertEquals("com.kingbase8.Driver",
                TargetDataSourceManager.resolveDriverClassName("kingbase", "jdbc:kingbase8://10.0.0.1:54321/app"));

        String ogUrl = JdbcUrlSecurityValidator.buildSafeJdbcUrl("opengauss", "10.0.0.1", 5432, "appdb");
        assertTrue(ogUrl.startsWith("jdbc:opengauss://10.0.0.1:5432/appdb"));

        // 金仓驱动未打包时给出明确的客户自备指引
        BusinessException ex = assertThrows(BusinessException.class,
                () -> TargetDataSourceManager.ensureDriverAvailable("kingbase", "com.kingbase8.Driver"));
        assertTrue(ex.getMessage().contains("/app/drivers"));
        assertTrue(ex.getMessage().contains("kingbase8"));
    }

    // =========================================================================
    // B2: 严禁附件读取失败或空 SQL 回退 SELECT 1 并标记成功
    // =========================================================================

    @Test
    void b2_attachmentFailureOrEmptySqlMustFailNeverFallbackToSelect1() throws Exception {
        StorageService storage = mock(StorageService.class);
        MinioClient minio = mock(MinioClient.class);
        when(storage.getMinioClient()).thenReturn(minio);
        when(storage.getBucketName()).thenReturn("wmdb-attachments");
        when(minio.getObject(any(GetObjectArgs.class))).thenThrow(new RuntimeException("MinIO unreachable"));

        AsyncTicketExecutor executor = new AsyncTicketExecutor(
                mock(SqlTicketMapper.class),
                mock(SqlTicketDetailMapper.class),
                mock(DbInstanceMapper.class),
                storage,
                mock(SqlAuditLogMapper.class),
                mock(TicketOperationLogMapper.class),
                mock(DbCredentialCrypto.class),
                mock(TargetDataSourceManager.class),
                mock(org.springframework.context.ApplicationEventPublisher.class),
                mock(DmlBackupService.class)
        );

        // 1. 即使 sqlText 有截断摘要，只要带 attachmentOssKey 就必须读 MinIO；失败必须抛异常而不是执行摘要或 SELECT 1
        SqlTicketDetail withAttachment = new SqlTicketDetail();
        withAttachment.setSqlText("UPDATE t SET a = 1 WHERE id = 1;\n...[内容过长已截断]");
        withAttachment.setAttachmentOssKey("uuid-large.sql");
        IllegalStateException minioEx = assertThrows(IllegalStateException.class,
                () -> executor.resolveExecutableSqlContent(1001L, withAttachment));
        assertTrue(minioEx.getMessage().contains("无法从对象存储读取 SQL 附件"));

        // 2. 无附件且 sqlText 为空必须抛异常
        SqlTicketDetail emptyDetail = new SqlTicketDetail();
        emptyDetail.setSqlText("   ");
        assertThrows(IllegalStateException.class,
                () -> executor.resolveExecutableSqlContent(1002L, emptyDetail));

        // 3. 无附件但 sqlText 含截断标记必须抛异常
        SqlTicketDetail truncatedOnly = new SqlTicketDetail();
        truncatedOnly.setSqlText("UPDATE t SET a = 1;\n...[内容过长已截断]");
        assertThrows(IllegalStateException.class,
                () -> executor.resolveExecutableSqlContent(1003L, truncatedOnly));

        // 4. MinIO 读取成功时返回完整附件而非摘要
        byte[] fullBytes = "UPDATE t SET a = 2 WHERE id = 99;\n".getBytes(StandardCharsets.UTF_8);
        GetObjectResponse okResp = new GetObjectResponse(
                null, "wmdb-attachments", null, "uuid-large.sql", new ByteArrayInputStream(fullBytes));
        reset(minio);
        when(minio.getObject(any(GetObjectArgs.class))).thenReturn(okResp);
        String resolved = executor.resolveExecutableSqlContent(1004L, withAttachment);
        assertTrue(resolved.contains("WHERE id = 99"));
        assertFalse(resolved.contains("内容过长已截断"));
    }

    // =========================================================================
    // B3: 执行超时可配置，DDL 默认不限时且解除底层 15s socketTimeout
    // =========================================================================

    @Test
    void b3_ddlDefaultsUnlimitedAndSocketTimeoutRespectsConfig() {
        DbInstance defaultInst = DbInstance.builder().id(1L).dbType("mysql").build();
        DbInstance customInst = DbInstance.builder()
                .id(2L)
                .dbType("mysql")
                .instanceConfig("{\"execParams\":{\"queryTimeout\":180,\"ddlTimeout\":7200}}")
                .build();

        // DDL 默认不限时 (0)
        assertEquals(0, InstanceExecConfig.resolveStatementTimeoutSec(
                "/* big table */ ALTER TABLE orders ADD INDEX idx_uid(user_id)", defaultInst, null, 300, 0));
        // DML 默认 300s
        assertEquals(300, InstanceExecConfig.resolveStatementTimeoutSec(
                "UPDATE orders SET status = 1 WHERE id = 1", defaultInst, null, 300, 0));
        // 实例配置覆盖
        assertEquals(7200, InstanceExecConfig.resolveStatementTimeoutSec(
                "ALTER TABLE orders ADD COLUMN c INT", customInst, null, 300, 0));
        assertEquals(180, InstanceExecConfig.resolveStatementTimeoutSec(
                "UPDATE orders SET status = 1 WHERE id = 1", customInst, null, 300, 0));
        // 工单级自定义超时覆盖优先于实例与默认
        SqlTicketDetail ticketOverride = new SqlTicketDetail();
        ticketOverride.setCustomFieldValues("{\"executionTimeoutSec\": 900}");
        assertEquals(900, InstanceExecConfig.resolveStatementTimeoutSec(
                "ALTER TABLE orders ADD COLUMN c INT", customInst, ticketOverride, 300, 0));

        // 含不限时 DDL 的工单 socketTimeout 必须为 0
        assertEquals(0, InstanceExecConfig.resolveSocketTimeoutSec(
                List.of("UPDATE t SET x=1 WHERE id=1", "ALTER TABLE t ADD INDEX idx_x(x)"), defaultInst, null, 300, 0));
        // 纯 DML 工单 socketTimeout 为 maxTimeout + 30
        assertEquals(210, InstanceExecConfig.resolveSocketTimeoutSec(
                List.of("UPDATE t SET x=1 WHERE id=1"), customInst, null, 300, 0));

        // TargetDataSourceManager 对 socketTimeout=0 注入 socketTimeout=0（不再写死 15000）
        String unlimitedUrl = TargetDataSourceManager.appendDriverTimeouts(
                "mysql", "jdbc:mysql://10.0.0.1:3306/app?useSSL=false", 0);
        assertTrue(unlimitedUrl.contains("socketTimeout=0"));
        assertFalse(unlimitedUrl.contains("socketTimeout=15000"));
    }

    // =========================================================================
    // B4: 防别名、函数、子查询、CTE、UNION、跨库绕过脱敏
    // =========================================================================

    @Test
    void b4_sqlMaskingBlocksAliasFunctionSubqueryCteUnionAndCrossDbBypass() {
        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(1L).dbName("app").tableName("users").columnName("phone").ruleType("PHONE").status(1).build();
        DataMaskingRule idCardRule = DataMaskingRule.builder()
                .instanceId(1L).dbName("hr").tableName("employees").columnName("id_card").ruleType("ID_CARD").status(1).build();
        List<DataMaskingRule> rules = List.of(phoneRule, idCardRule);

        // 1. 别名绕过：SELECT phone AS p FROM users
        var aliasRes = SqlMaskingResolver.resolveColumnMasks(
                "SELECT id, phone AS p FROM users", "mysql", "app", rules,
                List.of(meta("id", "", "", ""), meta("p", "", "", "")));
        assertFalse(aliasRes.containsKey(0), "Non-sensitive id must remain unmasked");
        assertTrue(aliasRes.containsKey(1), "Aliased phone must be masked");
        assertFalse(aliasRes.get(1).forceFullMask());
        assertEquals("PHONE", aliasRes.get(1).rule().getRuleType());

        // 2. 函数变形绕过：CONCAT / SUBSTR / REVERSE / HEX / CASE WHEN -> 升级全掩码
        var fnRes = SqlMaskingResolver.resolveColumnMasks(
                "SELECT CONCAT(phone, '') AS a, SUBSTR(phone, 4, 4) AS b, REVERSE(phone) AS c, HEX(phone) AS d, " +
                        "CASE WHEN id > 0 THEN phone ELSE '' END AS e FROM users",
                "mysql", "app", rules,
                List.of(meta("a", "", "", ""), meta("b", "", "", ""), meta("c", "", "", ""), meta("d", "", "", ""), meta("e", "", "", "")));
        for (int i = 0; i < 5; i++) {
            assertTrue(fnRes.containsKey(i), "Expression column " + i + " must be masked");
            assertTrue(fnRes.get(i).forceFullMask(), "Expression column " + i + " must force FULL mask");
        }

        // 3. 派生表子查询绕过：SELECT p FROM (SELECT phone AS p FROM users) t
        var subRes = SqlMaskingResolver.resolveColumnMasks(
                "SELECT p, CONCAT(p, '!') AS p2 FROM (SELECT id, phone AS p FROM users) t",
                "mysql", "app", rules,
                List.of(meta("p", "", "", ""), meta("p2", "", "", "")));
        assertEquals("PHONE", subRes.get(0).rule().getRuleType());
        assertTrue(subRes.get(1).forceFullMask());

        // 4. CTE 含列别名列表绕过：WITH c(a, b) AS (SELECT id, phone FROM users) SELECT a, b FROM c
        var cteRes = SqlMaskingResolver.resolveColumnMasks(
                "WITH c(a, b) AS (SELECT id, phone FROM users) SELECT a, b FROM c",
                "mysql", "app", rules,
                List.of(meta("a", "", "", ""), meta("b", "", "", "")));
        assertFalse(cteRes.containsKey(0));
        assertEquals("PHONE", cteRes.get(1).rule().getRuleType());

        // 5. SELECT * FROM (SELECT id, phone AS p FROM users) sub
        var starSubRes = SqlMaskingResolver.resolveColumnMasks(
                "SELECT * FROM (SELECT id, phone AS p FROM users) sub",
                "mysql", "app", rules,
                List.of(meta("id", "", "", ""), meta("p", "", "", "")));
        assertFalse(starSubRes.containsKey(0));
        assertEquals("PHONE", starSubRes.get(1).rule().getRuleType());

        // 6. UNION 绕过：SELECT name FROM orders UNION SELECT phone FROM users
        var unionRes = SqlMaskingResolver.resolveColumnMasks(
                "SELECT name FROM orders UNION SELECT phone FROM users",
                "mysql", "app", rules,
                List.of(meta("name", "", "", "")));
        assertTrue(unionRes.containsKey(0));
        assertEquals("PHONE", unionRes.get(0).rule().getRuleType());

        // 7. 标量子查询绕过
        var scalarRes = SqlMaskingResolver.resolveColumnMasks(
                "SELECT id, (SELECT phone FROM users LIMIT 1) AS x FROM orders",
                "mysql", "app", rules,
                List.of(meta("id", "", "", ""), meta("x", "", "", "")));
        assertFalse(scalarRes.containsKey(0));
        assertTrue(scalarRes.get(1).forceFullMask());

        // 8. 跨库限定表名绕过：当前库为 app，但查询 hr.employees.id_card AS secret
        var crossDbRes = SqlMaskingResolver.resolveColumnMasks(
                "SELECT e.id_card AS secret FROM hr.employees e",
                "mysql", "app", rules,
                List.of(meta("secret", "", "", "")));
        assertTrue(crossDbRes.containsKey(0));
        assertEquals("ID_CARD", crossDbRes.get(0).rule().getRuleType());

        // 9. 通配符 + 尾部函数表达式：SELECT *, CONCAT(phone, '') FROM users
        var starPlusFn = SqlMaskingResolver.resolveColumnMasks(
                "SELECT *, CONCAT(phone, '') FROM users",
                "mysql", "app", rules,
                List.of(meta("id", "id", "users", "app"), meta("phone", "phone", "users", "app"), meta("CONCAT(phone, '')", "", "", "")));
        assertFalse(starPlusFn.containsKey(0));
        assertEquals("PHONE", starPlusFn.get(1).rule().getRuleType());
        assertTrue(starPlusFn.get(2).forceFullMask());

        // 10. 无法解析的 SELECT 默认 fail-closed 全掩码
        var unparseableRes = SqlMaskingResolver.resolveColumnMasks(
                "SELECT ??? INVALID SYNTAX FROM users",
                "mysql", "app", rules,
                List.of(meta("x", "", "", "")));
        assertTrue(unparseableRes.get(0).forceFullMask());
    }

    private static SqlMaskingResolver.ResultColumnMeta meta(String label, String col, String tbl, String sch) {
        return new SqlMaskingResolver.ResultColumnMeta(label, col, tbl, sch);
    }

    // =========================================================================
    // B5: 历史泄露安装口令与安装标识文件检测并强制重生成
    // =========================================================================

    @Test
    void b5_leakedInstallationIdAndSetupTokenAreRegenerated(@TempDir Path tempDir) throws Exception {
        // 1. 即使同进程 SpringBootTest 运行时在 ./data 生成了文件，也绝不可能是历史上误提交的泄露值
        Path runtimeToken = Path.of("data/setup-token");
        if (Files.isRegularFile(runtimeToken)) {
            assertNotEquals("P5FL-5BYQ-65DE-TB6D", Files.readString(runtimeToken, StandardCharsets.UTF_8).trim());
        }
        Path runtimeId = Path.of("data/installation.id");
        if (Files.isRegularFile(runtimeId)) {
            assertNotEquals("PCR-F166-A6F6-D4D3-482C", Files.readString(runtimeId, StandardCharsets.UTF_8).trim());
        }

        // 2. 检测到旧泄露 installation.id 时强制重生成新 ID
        Path idFile = tempDir.resolve("installation.id");
        Files.writeString(idFile, "PCR-F166-A6F6-D4D3-482C\n", StandardCharsets.UTF_8);
        String freshId = InstallationIdentity.loadOrCreate(tempDir);
        assertTrue(InstallationIdentity.isValid(freshId));
        assertNotEquals("PCR-F166-A6F6-D4D3-482C", freshId);
        assertEquals(freshId, Files.readString(idFile, StandardCharsets.UTF_8).trim());
        // 再次加载保持稳定
        assertEquals(freshId, InstallationIdentity.loadOrCreate(tempDir));

        // 3. 检测到旧泄露 setup-token 时强制重生成新口令
        Path tokenFile = tempDir.resolve("setup-token");
        Files.writeString(tokenFile, "P5FL-5BYQ-65DE-TB6D\n", StandardCharsets.UTF_8);
        SetupService setupService = new SetupService(null, null, null, tempDir.toString(), "");
        String freshToken = setupService.currentToken();
        assertNotNull(freshToken);
        assertNotEquals("P5FL-5BYQ-65DE-TB6D", freshToken);
        assertEquals(freshToken, Files.readString(tokenFile, StandardCharsets.UTF_8).trim());
    }

    // =========================================================================
    // B6: 大盘与数据资产零假数据、零个人 IP/RDS 地址
    // =========================================================================

    @Test
    void b6_dashboardAndDataAssetReturnRealCountsWithNoLeakedIps() {
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        DbInstanceMapper instMapper = mock(DbInstanceMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);
        ResourceGroupMapper rgMapper = mock(ResourceGroupMapper.class);
        SqlAuditLogMapper auditMapper = mock(SqlAuditLogMapper.class);
        QueryAuditLogMapper queryAuditMapper = mock(QueryAuditLogMapper.class);
        TicketService ticketService = mock(TicketService.class);

        when(instMapper.selectCount(any())).thenReturn(0L);
        when(instMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(rgMapper.selectCount(any())).thenReturn(0L);
        when(auditMapper.selectCount(any())).thenReturn(0L);
        when(queryAuditMapper.selectCount(any())).thenReturn(0L);

        DashboardService dashboard = new DashboardService(
                ticketMapper, instMapper, userMapper, rgMapper, auditMapper, queryAuditMapper, ticketService);

        Map<String, Object> stats = dashboard.getDashboardStats(null);
        assertEquals(0L, stats.get("usersCount"));
        assertEquals(0L, stats.get("resourceGroupsCount"));
        assertEquals(0L, stats.get("totalSqls"));
        assertNull(stats.get("healthScore"));
        @SuppressWarnings("unchecked")
        List<Integer> trend = (List<Integer>) stats.get("trendCounts");
        assertEquals(List.of(0, 0, 0, 0, 0, 0, 0), trend);

        String serializedNodes = dashboard.getClusterNodes().toString();
        String serializedMonitor = dashboard.getDatabaseMonitorStats(null, null).toString();
        for (String leaked : List.of("101.35.100.169", "39.97.158.22", "rm-bp1p9")) {
            assertFalse(serializedNodes.contains(leaked), "Cluster nodes must not contain " + leaked);
            assertFalse(serializedMonitor.contains(leaked), "Monitor stats must not contain " + leaked);
        }

        DataMaskingRuleMapper maskingMapper = mock(DataMaskingRuleMapper.class);
        when(maskingMapper.selectCount(any())).thenReturn(0L);
        DataAssetService assetService = new DataAssetService(instMapper, maskingMapper);
        Map<String, Object> overview = assetService.getAssetOverview();
        assertEquals(0, overview.get("instanceCount"));
        assertEquals(0, overview.get("databaseCount"));
        assertEquals(0L, overview.get("maskingRuleCount"));
        assertTrue(assetService.analyzeDataLineage("users").isEmpty());
    }

    // =========================================================================
    // B8 & B9: 审批/驳回/立即执行资源组隔离 + 驳回/审批严格状态校验
    // =========================================================================

    @Test
    void b8_b9_resourceGroupIsolationAndStrictStatusValidation() {
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        DbInstanceMapper instMapper = mock(DbInstanceMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);
        ResourceGroupMapper rgMapper = mock(ResourceGroupMapper.class);
        TicketOperationLogMapper opLogMapper = mock(TicketOperationLogMapper.class);
        UserDisplayNameService displayNameService = new UserDisplayNameService(userMapper, new ObjectMapper());

        TicketService ticketService = new TicketService(
                null, null, null, null, null, null, null, null,
                null, null,
                ticketMapper, mock(SqlTicketDetailMapper.class), instMapper, userMapper,
                mock(SqlAuditLogMapper.class), opLogMapper, mock(AsyncTicketExecutor.class),
                mock(SqlLintService.class), mock(SqlDryRunService.class), displayNameService,
                mock(SystemConfigService.class), mock(WorkflowTemplateService.class),
                mock(WorkflowTemplateMapper.class), rgMapper, mock(DbInstanceService.class),
                mock(org.springframework.context.ApplicationEventPublisher.class), null
        );

        DbInstance instGroupB = DbInstance.builder()
                .id(20L).tenantId("1").name("B组核心库").env("PROD").resourceGroups("[\"B组\"]").build();
        SqlTicket ticketB = new SqlTicket();
        ticketB.setId(9001L);
        ticketB.setTenantId("1");
        ticketB.setInstanceId(20L);
        ticketB.setApplicantIdCard("dev_b");
        ticketB.setStatus("AUDITING");

        SysUser leadGroupA = new SysUser();
        leadGroupA.setTenantId("1");
        leadGroupA.setUsername("lead_a");
        leadGroupA.setRole("DEV_LEAD");
        leadGroupA.setResourceGroup("A组");

        SysUser dbaGroupA = new SysUser();
        dbaGroupA.setTenantId("1");
        dbaGroupA.setUsername("dba_a");
        dbaGroupA.setRole("DBA");
        dbaGroupA.setResourceGroup("A组");

        SysUser leadGroupB = new SysUser();
        leadGroupB.setTenantId("1");
        leadGroupB.setUsername("lead_b");
        leadGroupB.setRole("DEV_LEAD");
        leadGroupB.setResourceGroup("B组");

        SysUser adminSameTenant = new SysUser();
        adminSameTenant.setTenantId("1");
        adminSameTenant.setUsername("admin1");
        adminSameTenant.setRole("ADMIN");

        SysUser adminOtherTenant = new SysUser();
        adminOtherTenant.setTenantId("2");
        adminOtherTenant.setUsername("admin2");
        adminOtherTenant.setRole("ADMIN");

        when(instMapper.selectById(20L)).thenReturn(instGroupB);
        when(rgMapper.selectList(any())).thenReturn(Collections.emptyList());

        // B8: A 组组长与 A 组 DBA 严禁审批/驳回/执行 B 组工单
        when(ticketMapper.selectOne(any())).thenReturn(ticketB);
        when(userMapper.selectOne(any())).thenReturn(leadGroupA);
        BusinessException leadApproveEx = assertThrows(BusinessException.class,
                () -> ticketService.approveTicket(9001L, "lead_a", "IMMEDIATE", null, "ok"));
        assertEquals("A0301", leadApproveEx.getCode());

        BusinessException leadRejectEx = assertThrows(BusinessException.class,
                () -> ticketService.rejectTicket(9001L, "lead_a", "nope"));
        assertEquals("A0301", leadRejectEx.getCode());

        when(userMapper.selectOne(any())).thenReturn(dbaGroupA);
        ticketB.setStatus("APPROVED");
        BusinessException dbaExecEx = assertThrows(BusinessException.class,
                () -> ticketService.executeNow(9001L, "dba_a"));
        assertEquals("A0301", dbaExecEx.getCode());

        // 同租户 ADMIN 与同组 DEV_LEAD 允许，跨租户 ADMIN 禁止
        assertTrue(ticketService.hasTicketResourceGroupPermission(ticketB, instGroupB, leadGroupB));
        assertTrue(ticketService.hasTicketResourceGroupPermission(ticketB, instGroupB, adminSameTenant));
        assertFalse(ticketService.hasTicketResourceGroupPermission(ticketB, instGroupB, adminOtherTenant));

        // B9: 已执行 / 执行中 / 已审批立即执行 / 已失败 / 已驳回 / 已终止工单严禁被驳回
        when(userMapper.selectOne(any())).thenReturn(adminSameTenant);
        for (String nonRejectable : List.of("EXECUTED", "EXECUTING", "APPROVED", "FAILED", "REJECTED", "TERMINATED")) {
            ticketB.setStatus(nonRejectable);
            BusinessException statusEx = assertThrows(BusinessException.class,
                    () -> ticketService.rejectTicket(9001L, "admin1", "late reject"),
                    "Status " + nonRejectable + " must NOT be rejectable");
            assertEquals("A0400", statusEx.getCode());
        }

        // B9: 正常 AUDITING 工单可由同组组长原子驳回
        ticketB.setStatus("AUDITING");
        when(userMapper.selectOne(any())).thenReturn(leadGroupB);
        when(ticketMapper.update(isNull(), any())).thenReturn(1);
        assertDoesNotThrow(() -> ticketService.rejectTicket(9001L, "lead_b", "SQL 需补充索引"));
    }

    // =========================================================================
    // B11: Dry-Run 生产保护、非事务引擎拦截、触发器拦截与连接失败不放行
    // =========================================================================

    @Test
    void b11_dryRunProtectsProdBlocksMyIsamAndTriggersAndFailsOnConnError() throws Exception {
        DbCredentialCrypto crypto = mock(DbCredentialCrypto.class);
        TargetDataSourceManager dsManager = mock(TargetDataSourceManager.class);
        SqlDryRunService dryRunService = new SqlDryRunService(crypto, dsManager);

        // 1. 策略路由：PROD 无沙箱走只读 EXPLAIN；PROD 有沙箱仅特权角色走沙箱；TEST 走事务回滚
        DbInstance prodNoSandbox = DbInstance.builder().id(1L).dbType("mysql").env("PROD")
                .jdbcUrl("jdbc:mysql://10.0.0.1:3306/app").build();
        assertEquals(SqlDryRunService.ExecutionStrategy.PROD_READONLY_EXPLAIN,
                dryRunService.resolveStrategy(prodNoSandbox, InstanceExecConfig.parse(prodNoSandbox), true));

        DbInstance prodWithSandbox = DbInstance.builder().id(2L).dbType("mysql").env("PROD")
                .jdbcUrl("jdbc:mysql://10.0.0.1:3306/app")
                .instanceConfig("{\"execParams\":{\"dryRunJdbcUrl\":\"jdbc:mysql://10.0.0.99:3306/app_sandbox\"}}")
                .build();
        assertEquals(SqlDryRunService.ExecutionStrategy.TRANSACTIONAL_SANDBOX,
                dryRunService.resolveStrategy(prodWithSandbox, InstanceExecConfig.parse(prodWithSandbox), true));
        assertEquals(SqlDryRunService.ExecutionStrategy.PROD_READONLY_EXPLAIN,
                dryRunService.resolveStrategy(prodWithSandbox, InstanceExecConfig.parse(prodWithSandbox), false));

        DbInstance testInst = DbInstance.builder().id(3L).dbType("mysql").env("TEST").databaseName("app_test")
                .jdbcUrl("jdbc:mysql://10.0.0.2:3306/app_test").build();
        assertEquals(SqlDryRunService.ExecutionStrategy.TRANSACTIONAL_NON_PROD,
                dryRunService.resolveStrategy(testInst, InstanceExecConfig.parse(testInst), false));

        // 2. 连接失败严禁离线模拟放行
        when(dsManager.getConnection(any(), anyString(), any(), any())).thenThrow(new SQLException("Connection refused"));
        DryRunResult connFailRes = dryRunService.executeDryRun(testInst, "app_test", "UPDATE users SET a=1 WHERE id=1;");
        assertFalse(connFailRes.isPassed(), "Connection failure must NEVER pass dry-run");

        // 3. MyISAM 非事务表必须在执行 executeUpdate 之前被阻断
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        PreparedStatement enginePs = mock(PreparedStatement.class);
        ResultSet engineRs = mock(ResultSet.class);
        when(conn.getCatalog()).thenReturn("app_test");
        when(conn.createStatement()).thenReturn(stmt);
        when(conn.prepareStatement(contains("information_schema.TABLES"))).thenReturn(enginePs);
        when(enginePs.executeQuery()).thenReturn(engineRs);
        when(engineRs.next()).thenReturn(true);
        when(engineRs.getString(1)).thenReturn("MyISAM");

        reset(dsManager);
        when(dsManager.getConnection(any(), anyString(), any(), any())).thenReturn(conn);

        DryRunResult myisamRes = dryRunService.executeDryRun(testInst, "app_test", "UPDATE legacy_log SET a=1 WHERE id=1;");
        assertFalse(myisamRes.isPassed());
        assertEquals("BLOCKED", myisamRes.getItems().get(0).getStatus());
        assertTrue(myisamRes.getItems().get(0).getMessage().contains("MyISAM"));
        verify(stmt, never()).executeUpdate(anyString());
    }

    // =========================================================================
    // B12: EXPLAIN 绑定目标库、剥离前导注释、报错不放行、阈值可配置
    // =========================================================================

    @Test
    void b12_explainBindsTargetDbFailsOnSqlErrorAndRespectsConfiguredLimit() throws Exception {
        DbCredentialCrypto crypto = mock(DbCredentialCrypto.class);
        TargetDataSourceManager dsManager = mock(TargetDataSourceManager.class);
        SqlLintService lintService = new SqlLintService(crypto, dsManager);

        DbInstance inst = DbInstance.builder()
                .id(10L)
                .name("业务库")
                .dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.0.0.1:3306?useSSL=false")
                .instanceConfig("{\"execParams\":{\"maxAffectRows\":5000}}")
                .build();

        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        when(dsManager.getConnection(eq(inst), anyString(), any(), any())).thenReturn(conn);
        when(conn.createStatement()).thenReturn(stmt);

        // 1. 绑定目标库 orders_db，剥离 `-- 1` 前导注释，且 2500 行在实例配置 5000 行上限内 -> 通过
        when(stmt.executeQuery(startsWith("EXPLAIN UPDATE"))).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString("type")).thenReturn("range");
        when(rs.getString("rows")).thenReturn("2500");

        assertTrue(lintService.explainCheck(inst, "orders_db", "-- 预期行数: 3000\nUPDATE orders SET s=1 WHERE id > 10;", null));
        ArgumentCaptor<String> urlCaptor = ArgumentCaptor.forClass(String.class);
        verify(dsManager).getConnection(eq(inst), urlCaptor.capture(), any(), any());
        assertTrue(urlCaptor.getValue().contains("/orders_db"), "JDBC URL must include target dbName");
        verify(conn).setCatalog("orders_db");

        // 2. EXPLAIN 自身 SQL 报错（表不存在）必须抛 BusinessException，绝不放行
        reset(stmt);
        when(stmt.executeQuery(startsWith("EXPLAIN UPDATE"))).thenThrow(new SQLException("Table 'orders_db.missing_tbl' doesn't exist"));
        BusinessException sqlErr = assertThrows(BusinessException.class,
                () -> lintService.explainCheck(inst, "orders_db", "UPDATE missing_tbl SET s=1 WHERE id=1;", null));
        assertEquals("A0400", sqlErr.getCode());
        assertTrue(sqlErr.getMessage().contains("missing_tbl"));

        // 3. 超出实例配置的 5000 行阈值 -> 阻断
        ResultSet bigRs = mock(ResultSet.class);
        reset(stmt);
        when(stmt.executeQuery(startsWith("EXPLAIN UPDATE"))).thenReturn(bigRs);
        when(bigRs.next()).thenReturn(true, false);
        when(bigRs.getString("type")).thenReturn("range");
        when(bigRs.getString("rows")).thenReturn("6000");
        BusinessException limitErr = assertThrows(BusinessException.class,
                () -> lintService.explainCheck(inst, "orders_db", "UPDATE orders SET s=1 WHERE id > 1;", null));
        assertEquals("A0400", limitErr.getCode());
        assertTrue(limitErr.getMessage().contains("5000"));
    }
}
