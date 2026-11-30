package com.wmdb.runner;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.security.DbCredentialCrypto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 仅限本地开发演练环境（@Profile({"dev","local"}) + 显式开关）的测试数据初始化器
 * <p>
 * 安全约束：
 * 1. 生产环境默认不加载；
 * 2. 严禁覆盖已存在账号的密码、角色或启用状态；
 * 3. 严禁植入直连平台自身库 root 或含 allowMultiQueries=true 的高危实例。
 * </p>
 */
@Slf4j
@Component
@Order(10)
@Profile({"dev", "local"})
@ConditionalOnProperty(name = "wmdb.seed-test-data.enabled", havingValue = "true", matchIfMissing = false)
@RequiredArgsConstructor
public class TestDataInitializerRunner implements CommandLineRunner {

    private final SysUserMapper sysUserMapper;
    private final SysRoleMapper sysRoleMapper;
    private final ResourceGroupMapper resourceGroupMapper;
    private final SqlTicketMapper sqlTicketMapper;
    private final SqlTicketDetailMapper sqlTicketDetailMapper;
    private final SqlAuditLogMapper sqlAuditLogMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final WorkflowTemplateMapper workflowTemplateMapper;
    private final PasswordEncoder passwordEncoder;
    private final DbCredentialCrypto dbCredentialCrypto;

    @Override
    public void run(String... args) {
        log.info("====== [DEV ONLY] 开始初始化本地开发测试数据 ======");
        initRoles();
        initResourceGroups();
        initTestAccounts();
        initDevSandboxInstances();
        initRealisticTickets();
        log.info("====== [DEV ONLY] 本地开发测试数据初始化完成 ======");
    }

    private void initRoles() {
        ensureRole("ADMIN", "系统超级管理员", "拥有全系统最高审批与全局管理特权");
        ensureRole("DEV_LEAD", "业务开发组长", "负责业务工单初审与资源组权限");
        ensureRole("DBA", "核心数据库管理员", "负责生产数据库变更复核、执行与运维");
        ensureRole("AUDITOR", "安全合规审计员", "负责数据合规审计与慢SQL审查");
        ensureRole("DEV", "开发工程师", "负责工单发起、SQL编写与查询");
    }

    private void ensureRole(String code, String name, String desc) {
        try {
            SysRole exist = sysRoleMapper.selectOne(new QueryWrapper<SysRole>().eq("role_code", code));
            if (exist == null) {
                SysRole r = SysRole.builder()
                        .tenantId("1")
                        .roleCode(code)
                        .roleName(name)
                        .description(desc)
                        .build();
                sysRoleMapper.insert(r);
            }
        } catch (Exception e) {
            log.debug("Role init note: {}", e.getMessage());
        }
    }

    private void initResourceGroups() {
        ensureGroup("车险承保资源组", "财险业务部", "dev_lead_auto", "dba_ops", "主要负责车险承保、核心保单流转库变更");
        ensureGroup("销管系统资源组", "渠道管理部", "leader_sales", "dba_ops", "负责代理人、佣金结算与机构组织树");
        ensureGroup("理赔服务核心组", "理赔运营部", "dev_lead_auto", "dba_master", "负责报案理赔、核赔与定损核心表结构变更");
        ensureGroup("默认核心业务资源组", "基础技术架构组", "dev_lead_auto", "dba_ops", "全域基础核心变更保障组");
    }

    private void ensureGroup(String groupName, String deptName, String devLead, String dbaLead, String desc) {
        try {
            ResourceGroup exist = resourceGroupMapper.selectOne(new QueryWrapper<ResourceGroup>().eq("group_name", groupName));
            if (exist == null) {
                ResourceGroup rg = ResourceGroup.builder()
                        .tenantId("1")
                        .groupName(groupName)
                        .deptName(deptName)
                        .devLead(devLead)
                        .dbaLead(dbaLead)
                        .description(desc)
                        .build();
                resourceGroupMapper.insert(rg);
            }
        } catch (Exception e) {
            log.debug("Group init note: {}", e.getMessage());
        }
    }

    private void initTestAccounts() {
        ensureUserIfAbsent("dev_lead_auto", "张伟", "DEV_LEAD", "车险承保资源组, 理赔服务核心组", "13800000002", "310101198802020002", "zhangwei_lead@wmdb.local");
        ensureUserIfAbsent("leader_sales", "陈敏", "DEV_LEAD", "销管系统资源组", "13800000012", "310101198805050012", "chenmin_lead@wmdb.local");
        ensureUserIfAbsent("dba_ops", "赵工", "DBA", "默认核心业务资源组", "13800000003", "310101199003030003", "zhaodba@wmdb.local");
        ensureUserIfAbsent("dba_master", "钱工", "DBA", "默认核心业务资源组", "13800000013", "310101199006060013", "qiandba@wmdb.local");
        ensureUserIfAbsent("sec_auditor", "李安全", "AUDITOR", "默认核心业务资源组", "13800000004", "310101199204040004", "lisecurity@wmdb.local");
        ensureUserIfAbsent("test_dev", "张三", "DEV", "车险承保资源组, 销管系统资源组", "13800000005", "310101199505050005", "zhangsan_dev@wmdb.local");
    }

    /**
     * 仅在账号完全不存在时插入，绝不覆盖已有账号的密码、角色或状态。
     */
    private void ensureUserIfAbsent(String username, String realName, String role, String resourceGroup, String phone, String idCard, String email) {
        SysUser exist = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("username", username).last("LIMIT 1"));
        if (exist != null) {
            return;
        }
        String devInitPwdHash = passwordEncoder.encode("DevPass#2026");
        SysUser user = new SysUser();
        user.setTenantId("1");
        user.setUsername(username);
        user.setRealName(realName);
        user.setRole(role);
        user.setResourceGroup(resourceGroup);
        user.setPhone(phone);
        user.setIdCard(idCard);
        user.setEmail(email);
        user.setPasswordHash(devInitPwdHash);
        user.setPasswordCipher(devInitPwdHash);
        user.setStatus(1);
        sysUserMapper.insert(user);
        log.info("[DEV ONLY] Seeded dev account: {} ({}) role={}", username, realName, role);
    }

    /**
     * 仅植入隔离的非特权本地演练沙箱库（禁止连接平台自身库、禁止 root、禁止 allowMultiQueries=true）
     */
    private void initDevSandboxInstances() {
        try {
            DbInstance sandboxInst = dbInstanceMapper.selectOne(new QueryWrapper<DbInstance>().eq("name", "本地隔离演练沙箱库 (DEV)"));
            if (sandboxInst == null) {
                sandboxInst = new DbInstance();
                sandboxInst.setTenantId("1");
                sandboxInst.setName("本地隔离演练沙箱库 (DEV)");
                sandboxInst.setDbType("mysql");
                sandboxInst.setHost("127.0.0.1");
                sandboxInst.setPort(3306);
                sandboxInst.setUsername("pacer_sandbox");
                sandboxInst.setPasswordCipher(dbCredentialCrypto.encrypt("sandbox_dev_only"));
                sandboxInst.setDatabaseName("pacer_sandbox");
                sandboxInst.setJdbcUrl("jdbc:mysql://127.0.0.1:3306/pacer_sandbox?useUnicode=true&characterEncoding=utf-8&useSSL=false&serverTimezone=UTC&allowLoadLocalInfile=false&autoDeserialize=false&allowMultiQueries=false");
                sandboxInst.setEnv("PROD"); // 默认不自动免审直执行
                sandboxInst.setStatus("APPROVED");
                sandboxInst.setResourceGroups("[\"默认核心业务资源组\",\"车险承保资源组\"]");
                sandboxInst.setTags("[\"本地演练\",\"隔离沙箱\"]");
                sandboxInst.setSupportedOps("[\"支持上线\",\"支持查询\",\"支持DML变更\"]");
                sandboxInst.setConnectionTunnel("DIRECT");
                dbInstanceMapper.insert(sandboxInst);
                log.info("[DEV ONLY] Seeded isolated sandbox instance: {}", sandboxInst.getName());
            }
        } catch (Exception e) {
            log.warn("initDevSandboxInstances exception: {}", e.getMessage());
        }
    }

    private void initRealisticTickets() {
        Long inst1 = 1L;
        Long count = sqlTicketMapper.selectCount(new QueryWrapper<>());
        if (count != null && count >= 6) {
            return;
        }
        createTicketIfNotExist(
                1788001001001L,
                "test_dev",
                inst1,
                "SQL_AUDIT",
                "AUDITING",
                "[目标库: pacer_sandbox] 本地研发演练变更示例",
                "-- 1\nUPDATE demo_config SET value = 'v2' WHERE id = 1;",
                "-- 1\nUPDATE demo_config SET value = 'v1' WHERE id = 1;",
                1,
                null
        );
    }

    private SqlTicket createTicketIfNotExist(Long ticketId, String applicantUsername, Long instanceId, String type,
                                             String status, String reason, String sqlText, String rollbackSql,
                                             Integer affectRows, String executionWindow) {
        SqlTicket exist = sqlTicketMapper.selectById(ticketId);
        if (exist != null) {
            return exist;
        }

        SqlTicket ticket = new SqlTicket();
        ticket.setId(ticketId);
        ticket.setBusinessKey(UUID.randomUUID().toString());
        ticket.setApplicantIdCard(applicantUsername);
        ticket.setInstanceId(instanceId);
        ticket.setType(type);
        ticket.setStatus(status);
        ticket.setReason(reason);
        ticket.setExecutionWindow(executionWindow);
        sqlTicketMapper.insert(ticket);

        SqlTicketDetail detail = new SqlTicketDetail();
        detail.setId(ticketId + 1);
        detail.setTicketId(ticketId);
        detail.setSqlText(sqlText);
        detail.setRollbackSqlText(rollbackSql);
        detail.setAffectRowsEstimate(affectRows != null ? affectRows : 1);
        sqlTicketDetailMapper.insert(detail);
        return ticket;
    }
}
