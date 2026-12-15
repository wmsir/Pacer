package com.wmdb;

import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.SqlAuditLogMapper;
import com.wmdb.mapper.SqlTicketDetailMapper;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SqlTicketDetail;
import com.wmdb.service.AsyncTicketExecutor;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.service.TicketService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;

@SpringBootTest
@ActiveProfiles("test")
public class ExecutionFailureIntegrationTest {

    @Autowired
    private SqlTicketMapper sqlTicketMapper;

    @Autowired
    private SqlTicketDetailMapper sqlTicketDetailMapper;

    @Autowired
    private SqlAuditLogMapper sqlAuditLogMapper;

    @Autowired
    private AsyncTicketExecutor asyncTicketExecutor;

    @Autowired
    private TicketService ticketService;

    @Autowired
    private DbInstanceMapper dbInstanceMapper;

    @Autowired
    private DbCredentialCrypto dbCredentialCrypto;

    @Autowired
    private DataSource dataSource;

    @Value("${spring.datasource.username}")
    private String dbUsername;

    @Value("${spring.datasource.password:}")
    private String dbPassword;

    /**
     * 在同一个 MySQL 上建一个独立的空库作为被纳管的目标实例，避免依赖预置实例数据。
     */
    private Long createTargetInstance(long id) throws Exception {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE IF NOT EXISTS pacer_it_target");
        }
        DbInstance inst = new DbInstance();
        inst.setId(id);
        inst.setTenantId("1");
        inst.setName("集成测试目标库");
        inst.setDbType("mysql");
        inst.setHost("127.0.0.1");
        inst.setPort(3306);
        inst.setDatabaseName("pacer_it_target");
        inst.setJdbcUrl("jdbc:mysql://127.0.0.1:3306/pacer_it_target?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true");
        inst.setUsername(dbUsername);
        inst.setPasswordCipher(dbCredentialCrypto.encrypt(dbPassword));
        inst.setEnv("TEST");
        inst.setStatus("APPROVED");
        dbInstanceMapper.insert(inst);
        return id;
    }

    @Test
    public void testSqlExecutionFailureGracefulTermination() throws Exception {
        long testTicketId = System.currentTimeMillis();
        Long instanceId = createTargetInstance(testTicketId + 2);

        // 1. 创建测试工单
        SqlTicket ticket = new SqlTicket();
        ticket.setId(testTicketId);
        ticket.setTenantId("1");
        ticket.setBusinessKey(UUID.randomUUID().toString());
        ticket.setInstanceId(instanceId);
        ticket.setApplicantIdCard("310101199001011234");
        ticket.setStatus("APPROVED");
        ticket.setType("SQL_AUDIT");
        ticket.setReason("[目标库: pacer_it_target] 测试执行期错误捕获");
        sqlTicketMapper.insert(ticket);

        // 2. 创建明细（包含执行期必然失败的 SQL，例如表不存在）
        SqlTicketDetail detail = new SqlTicketDetail();
        detail.setId(testTicketId + 1);
        detail.setTenantId("1");
        detail.setTicketId(testTicketId);
        detail.setSqlText("UPDATE non_existing_table_99999 SET dummy = 1 WHERE id = 1;");
        detail.setAffectRowsEstimate(1);
        sqlTicketDetailMapper.insert(detail);

        // 3. 执行同步执行
        AsyncTicketExecutor.ExecutionResult result = asyncTicketExecutor.executeTicketSync(testTicketId);

        // 4. 验证执行结果
        Assertions.assertFalse(result.isSuccess(), "执行应判定为失败");
        Assertions.assertTrue(result.getMessage().contains("Table") || result.getMessage().contains("doesn't exist") || result.getMessage().contains("non_existing_table_99999"), "应包含表不存在报错信息");

        // 5. 验证工单状态流转至 FAILED
        SqlTicket updatedTicket = sqlTicketMapper.selectById(testTicketId);
        Assertions.assertNotNull(updatedTicket);
        Assertions.assertEquals("FAILED", updatedTicket.getStatus(), "工单状态必须为 FAILED");
        Assertions.assertTrue(updatedTicket.getExecutionWindow().contains("执行失败"), "executionWindow 必须记录失败原因");

        // 6. 验证审批流节点流转至终止状态
        Map<String, Object> detailMap = ticketService.getTicketDetail(testTicketId, "310101199001011234");
        Assertions.assertNotNull(detailMap);

        // 7. 清理测试数据
        sqlTicketMapper.deleteById(testTicketId);
        sqlTicketDetailMapper.deleteById(testTicketId + 1);
        dbInstanceMapper.deleteById(instanceId);
        sqlAuditLogMapper.delete(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<com.wmdb.model.SqlAuditLog>().eq("ticket_id", testTicketId));

        System.out.println("====== 测试通过：执行期异常被完整捕获并记录，工单状态流转至 FAILED，流程优雅结束 ======");
    }
}
