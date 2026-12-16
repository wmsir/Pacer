package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.ResourceGroupMapper;
import com.wmdb.model.ResourceGroup;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 资源组业务服务
 *
 * @author wm
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ResourceGroupService {

    private final ResourceGroupMapper resourceGroupMapper;
    private final DataSource dataSource;

    @PostConstruct
    public void initTableAndDefaultData() {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData md = conn.getMetaData();
            String catalog = conn.getCatalog();
            String schema = conn.getSchema();

            boolean exists = false;
            try (ResultSet rs = md.getTables(catalog, schema, "resource_group", new String[]{"TABLE"})) {
                if (rs.next()) {
                    exists = true;
                }
            }

            try (Statement stmt = conn.createStatement()) {
                if (!exists) {
                    String createTableSql = "CREATE TABLE IF NOT EXISTS resource_group (" +
                            "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY," +
                            "tenant_id VARCHAR(50) NOT NULL," +
                            "group_name VARCHAR(100) NOT NULL," +
                            "dept_name VARCHAR(100)," +
                            "dev_lead VARCHAR(100)," +
                            "dba_lead VARCHAR(100)," +
                            "description VARCHAR(500)," +
                            "workflow_templates TEXT," +
                            "form_config TEXT," +
                            "status INT DEFAULT 1," +
                            "create_time DATETIME," +
                            "UNIQUE KEY uk_tenant_group (tenant_id, group_name)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;";
                    stmt.execute(createTableSql);
                    log.info("Created table resource_group successfully.");
                } else {
                    try {
                        stmt.execute("ALTER TABLE resource_group ADD COLUMN workflow_templates TEXT;");
                    } catch (Exception ignored) {}
                    try {
                        stmt.execute("ALTER TABLE resource_group ADD COLUMN form_config TEXT;");
                    } catch (Exception ignored) {}
                }
            }

            // 清理并修复历史乱码数据
            try (Statement stmt = conn.createStatement()) {
                // 删除含有双重编码乱码标志的旧记录
                stmt.execute("DELETE FROM resource_group WHERE group_name LIKE '%Ã%' OR group_name LIKE '%ï%' OR group_name LIKE '%?%';");
            } catch (Exception ignored) {}

            String defaultFormConfig = "[{\"fieldKey\":\"releaseVersion\",\"fieldName\":\"上线发布版本号\",\"fieldType\":\"TEXT\",\"placeholder\":\"请输入本次发布的版本号（例如：V20260822.01）\",\"enabled\":true,\"required\":true},{\"fieldKey\":\"releaseDate\",\"fieldName\":\"上线执行日期 (年月日)\",\"fieldType\":\"DATE\",\"placeholder\":\"请选择计划上线年月日\",\"enabled\":true,\"required\":true},{\"fieldKey\":\"executionTimeRange\",\"fieldName\":\"允许执行时间窗口 (年月日 时分秒)\",\"fieldType\":\"DATETIME_RANGE\",\"placeholder\":\"选择允许变更执行的起止日期时间段\",\"enabled\":true,\"required\":false,\"defaultRange\":[\"2026-08-22 00:00:00\",\"2026-08-23 06:00:00\"]},{\"fieldKey\":\"demandNo\",\"fieldName\":\"关联需求/任务编号\",\"fieldType\":\"TEXT\",\"placeholder\":\"请输入 JIRA / 禅道任务单号（例如：REQ-2026-001）\",\"enabled\":true,\"required\":false}]";

            try (Statement stmt = conn.createStatement()) {
                stmt.execute("UPDATE resource_group SET form_config = '" + defaultFormConfig + "' WHERE form_config LIKE '%\"TIME_RANGE\"%' OR form_config IS NULL OR form_config = '';");
            } catch (Exception ignored) {}

            // 初始化预置干净标准数据
            Long count = resourceGroupMapper.selectCount(new QueryWrapper<>());
            // 仅在全新安装（尚无任何资源组）时预置通用示例，之后完全由管理员维护，重启不会覆盖修改
            if (count == null || count == 0) {
                List<ResourceGroup> defaults = List.of(
                        ResourceGroup.builder().tenantId("1").groupName("默认核心业务资源组").deptName("基础架构部").devLead("待指定").dbaLead("待指定").description("平台默认的通用业务资源组，可在「资源组管理」中修改或新增").workflowTemplates("[\"标准生产 SQL 变更审批流\",\"生产紧急变更极速放行通道\"]").formConfig(defaultFormConfig).status(1).createTime(new Date()).build(),
                        ResourceGroup.builder().tenantId("1").groupName("交易与订单资源组").deptName("业务研发部").devLead("待指定").dbaLead("待指定").description("示例：交易、订单等核心业务库的变更与查询").workflowTemplates("[\"标准生产 SQL 变更审批流\",\"高危 DDL 结构变更双人复核流程\"]").formConfig(defaultFormConfig).status(1).createTime(new Date()).build(),
                        ResourceGroup.builder().tenantId("1").groupName("数据分析与报表资源组").deptName("数据中台部").devLead("待指定").dbaLead("待指定").description("示例：分析库、报表库的只读查询与敏感数据导出").workflowTemplates("[\"敏感数据导出与脱敏审批流\"]").formConfig(defaultFormConfig).status(1).createTime(new Date()).build()
                );
                for (ResourceGroup rg : defaults) {
                    try {
                        ResourceGroup exist = resourceGroupMapper.selectOne(new QueryWrapper<ResourceGroup>().eq("group_name", rg.getGroupName()));
                        if (exist == null) {
                            resourceGroupMapper.insert(rg);
                        } else {
                            rg.setId(exist.getId());
                            if (exist.getFormConfig() == null || exist.getFormConfig().isEmpty()) {
                                rg.setFormConfig(defaultFormConfig);
                            }
                            resourceGroupMapper.updateById(rg);
                        }
                    } catch (Exception ignored) {}
                }
                log.info("Initialized default clean resource groups successfully.");
            }
        } catch (Exception e) {
            log.warn("Init resource_group table exception: {}", e.getMessage());
        }
    }

    public List<ResourceGroup> listResourceGroups(String keyword) {
        QueryWrapper<ResourceGroup> qw = new QueryWrapper<>();
        if (keyword != null && !keyword.trim().isEmpty()) {
            qw.like("group_name", keyword.trim())
                    .or()
                    .like("dept_name", keyword.trim())
                    .or()
                    .like("dev_lead", keyword.trim());
        }
        qw.orderByDesc("id");
        return resourceGroupMapper.selectList(qw);
    }

    public com.wmdb.model.PageResultDTO<ResourceGroup> pageResourceGroups(int page, int size, String keyword) {
        QueryWrapper<ResourceGroup> qw = new QueryWrapper<>();
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            qw.and(w -> w.like("group_name", kw)
                    .or().like("dept_name", kw)
                    .or().like("dev_lead", kw)
                    .or().like("dba_lead", kw)
                    .or().like("description", kw));
        }
        qw.orderByDesc("id");
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<ResourceGroup> mpPage =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(page > 0 ? page : 1, size > 0 ? size : 10);
        resourceGroupMapper.selectPage(mpPage, qw);
        return com.wmdb.model.PageResultDTO.from(mpPage);
    }

    public void saveResourceGroup(ResourceGroup group) {
        if (group.getGroupName() == null || group.getGroupName().trim().isEmpty()) {
            throw new BusinessException("A0400", "资源组名称不能为空");
        }
        if (group.getTenantId() == null || group.getTenantId().isEmpty()) {
            group.setTenantId("1");
        }
        if (group.getStatus() == null) {
            group.setStatus(1);
        }

        if (group.getId() == null) {
            group.setCreateTime(new Date());
            resourceGroupMapper.insert(group);
        } else {
            resourceGroupMapper.updateById(group);
        }
    }

    public void deleteResourceGroup(Long id) {
        resourceGroupMapper.deleteById(id);
    }
}
