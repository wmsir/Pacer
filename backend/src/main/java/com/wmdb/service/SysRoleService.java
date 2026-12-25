package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.SysRoleMapper;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.PageResultDTO;
import com.wmdb.model.SysRole;
import com.wmdb.model.SysUser;
import com.wmdb.model.SysUserDTO;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 角色与页签功能权限管理服务
 * <p>
 * 1. 彻底移除 testadmin1 硬编码角色归属后门，严格依赖 RBAC role 字段；
 * 2. 数据库物理分页 (selectPage + size<=100) 与参数化正则匹配，消除全表拉取内存分页；
 * 3. 复用 Spring 单例 ObjectMapper 与批量消歧，消除 N+1 查询；
 * 4. 角色成员/候选人返回脱敏用户摘要 DTO。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SysRoleService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final Pattern SAFE_ROLE_CODE = Pattern.compile("^[A-Za-z0-9_-]{1,50}$");
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final SysRoleMapper sysRoleMapper;
    private final SysUserMapper sysUserMapper;
    private final UserDisplayNameService userDisplayNameService;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private TriadComplianceService triadComplianceService;

    public static final String PERM_ALL = "[\"*\"]";
    public static final String PERM_DBA = "[\"/dashboard\",\"/ticket-list\",\"/ticket-create\",\"/batch-release\",\"/ai-sql-review\",\"/sql-audit-rules\",\"/data-query\",\"/query-access\",\"/data-export\",\"/data-masking\",\"/audit-dashboard\",\"/instance-list\",\"/instance-sessions\",\"/slow-query\",\"/instance-databases\",\"/instance-accounts\",\"/instance-params\",\"/schema-compare\",\"/resource-group-list\",\"/workflow-designer\",\"/time-windows\"]";
    public static final String PERM_DEV_LEAD = "[\"/dashboard\",\"/ticket-list\",\"/ticket-create\",\"/batch-release\",\"/ai-sql-review\",\"/sql-audit-rules\",\"/data-query\",\"/query-access\",\"/data-export\",\"/data-masking\",\"/audit-dashboard\",\"/slow-query\",\"/resource-group-list\",\"/workflow-designer\"]";
    public static final String PERM_DEV = "[\"/dashboard\",\"/ticket-list\",\"/ticket-create\",\"/batch-release\",\"/ai-sql-review\",\"/sql-audit-rules\",\"/data-query\",\"/query-access\",\"/data-export\",\"/slow-query\",\"/audit-dashboard\"]";
    public static final String PERM_AUDITOR = "[\"/dashboard\",\"/ticket-list\",\"/ai-sql-review\",\"/sql-audit-rules\",\"/query-access\",\"/data-export\",\"/data-masking\",\"/audit-dashboard\",\"/time-windows\",\"/license\",\"/settings\"]";

    @PostConstruct
    public void initDefaultRoles() {
        try {
            try { jdbcTemplate.execute("ALTER TABLE sys_role ADD COLUMN permissions TEXT"); } catch (Exception ignored) {}
            try { jdbcTemplate.execute("ALTER TABLE sys_user MODIFY COLUMN role VARCHAR(1000)"); } catch (Exception ignored) {}

            insertOrUpdateRole("ADMIN", "超级管理员", "拥有平台最高特权，具备全量功能页签、系统配置、租户管理与全权审批", PERM_ALL);
            insertOrUpdateRole("DBA", "核心数据库管理员", "负责数据库实例纳管、会话与账号管理、高危工单终审与 BPMN 流程编排", PERM_DBA);
            insertOrUpdateRole("DEV_LEAD", "业务开发组长", "负责业务工单初审、DML 审核、资源组分配与团队日常变更管控", PERM_DEV_LEAD);
            insertOrUpdateRole("DEV", "研发工程师", "拥有 SQL 工单提交、事务预执行校验、AI 智能审核与数据查询控制台权限", PERM_DEV);
            insertOrUpdateRole("AUDITOR", "安全合规审计员", "负责安全大盘监控、数据动态脱敏配置、审计日志核查与合规报表查看", PERM_AUDITOR);
            insertOrUpdateRole("OPS", "业务系统运维", "负责系统日常运维、实例监控调度与基础设施巡检", PERM_DEV_LEAD);
            insertOrUpdateRole("SECURITY", "数据安全官", "负责全平台敏感数据资产保护、动态脱敏算法与最高安全合规管控", PERM_AUDITOR);
        } catch (Exception e) {
            log.warn("初始化默认角色及页签权限异常: {}", e.getMessage());
        }
    }

    private void insertOrUpdateRole(String code, String name, String desc, String defaultPermissions) {
        SysRole existing = sysRoleMapper.selectOne(new QueryWrapper<SysRole>().eq("role_code", code));
        if (existing == null) {
            SysRole role = new SysRole();
            role.setTenantId("1");
            role.setRoleCode(code);
            role.setRoleName(name);
            role.setDescription(desc);
            role.setPermissions(defaultPermissions);
            sysRoleMapper.insert(role);
        } else {
            boolean changed = false;
            if (existing.getRoleName() == null || !existing.getRoleName().equals(name)) {
                existing.setRoleName(name);
                changed = true;
            }
            if (existing.getDescription() == null || existing.getDescription().isEmpty() || !existing.getDescription().equals(desc)) {
                existing.setDescription(desc);
                changed = true;
            }
            if (existing.getPermissions() == null || existing.getPermissions().trim().isEmpty()) {
                existing.setPermissions(defaultPermissions);
                changed = true;
            }
            if (changed) {
                sysRoleMapper.updateById(existing);
            }
        }
    }

    public List<SysRole> listRoles() {
        List<SysRole> list = sysRoleMapper.selectList(new QueryWrapper<>());
        if (list == null || list.isEmpty()) {
            initDefaultRoles();
            list = sysRoleMapper.selectList(new QueryWrapper<>());
        }
        enrichRoleMembers(list);
        return list;
    }

    public PageResultDTO<SysRole> pageRoles(int page, int size, String keyword) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size > 0 ? size : 10, MAX_PAGE_SIZE));
        QueryWrapper<SysRole> qw = new QueryWrapper<>();
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            String roleAlias = mapRoleAlias(kw);
            qw.and(w -> {
                w.like("role_name", kw).or().like("role_code", kw).or().like("description", kw);
                if (roleAlias != null) w.or().like("role_code", roleAlias);
            });
        }
        qw.orderByAsc("id");
        Page<SysRole> mpPage = new Page<>(safePage, safeSize);
        sysRoleMapper.selectPage(mpPage, qw);
        enrichRoleMembers(mpPage.getRecords());
        return PageResultDTO.from(mpPage);
    }

    private String mapRoleAlias(String kw) {
        if (kw == null) return null;
        String lower = kw.toLowerCase().trim();
        if (lower.contains("研发") || lower.contains("开发人员") || lower.contains("工程师")) return "DEV";
        if (lower.contains("组长") || lower.contains("主管") || lower.contains("dev_lead")) return "DEV_LEAD";
        if (lower.contains("管理员") || lower.contains("超管") || lower.contains("admin")) return "ADMIN";
        if (lower.contains("dba") || lower.contains("数据库管理员") || lower.contains("架构师")) return "DBA";
        if (lower.contains("审计") || lower.contains("合规") || lower.contains("auditor")) return "AUDITOR";
        if (lower.contains("运维") || lower.contains("ops")) return "OPS";
        if (lower.contains("安全") || lower.contains("cso") || lower.contains("security")) return "SECURITY";
        return null;
    }

    /**
     * S12/S13: 仅投影轻量列并按上限加载，本地一次聚合统计成员，消除全表实体加载与 N+1 查询
     */
    private void enrichRoleMembers(List<SysRole> roles) {
        if (roles == null || roles.isEmpty()) return;
        List<SysUser> users = sysUserMapper.selectList(new QueryWrapper<SysUser>()
                .select("id", "username", "real_name", "role")
                .eq("status", 1)
                .last("LIMIT 500"));

        Map<String, List<String>> membersByRole = new HashMap<>();
        if (users != null) {
            for (SysUser u : users) {
                List<String> uRoles = userDisplayNameService.parseRoles(u.getRole());
                String displayName = (u.getRealName() != null && !u.getRealName().trim().isEmpty())
                        ? u.getRealName().trim() : (u.getUsername() != null ? u.getUsername() : "未知用户");
                String label = (u.getUsername() != null && !u.getUsername().equalsIgnoreCase(displayName))
                        ? displayName + " (" + u.getUsername() + ")"
                        : displayName;
                for (String rc : uRoles) {
                    List<String> bucket = membersByRole.computeIfAbsent(rc.toUpperCase(Locale.ROOT), k -> new ArrayList<>());
                    if (!bucket.contains(label)) {
                        bucket.add(label);
                    }
                }
            }
        }
        for (SysRole role : roles) {
            String code = role.getRoleCode() != null ? role.getRoleCode().toUpperCase(Locale.ROOT) : "";
            List<String> memberNames = membersByRole.getOrDefault(code, Collections.emptyList());
            role.setMemberNames(memberNames);
            role.setMemberCount(memberNames.size());
        }
    }

    public void saveRole(SysRole role) {
        if (role.getTenantId() == null || role.getTenantId().isEmpty()) {
            role.setTenantId("1");
        }
        if (role.getPermissions() == null || role.getPermissions().trim().isEmpty()) {
            role.setPermissions(getDefaultPermissionsForCode(role.getRoleCode()));
        }
        if (role.getId() == null) {
            sysRoleMapper.insert(role);
        } else {
            sysRoleMapper.updateById(role);
        }
    }

    public void deleteRole(Long id) {
        sysRoleMapper.deleteById(id);
    }

    public String getDefaultPermissionsForCode(String roleCode) {
        if (roleCode == null) return PERM_DEV;
        return switch (roleCode.toUpperCase(Locale.ROOT)) {
            case "ADMIN", "SUPER_ADMIN" -> PERM_ALL;
            case "DBA" -> PERM_DBA;
            case "DEV_LEAD", "LEAD" -> PERM_DEV_LEAD;
            case "AUDITOR" -> PERM_AUDITOR;
            default -> PERM_DEV;
        };
    }

    public List<String> getPermissionsByRole(String roleCode) {
        if ("ADMIN".equalsIgnoreCase(roleCode) || "SUPER_ADMIN".equalsIgnoreCase(roleCode)) {
            return List.of("*");
        }
        SysRole role = sysRoleMapper.selectOne(new QueryWrapper<SysRole>().eq("role_code", roleCode));
        String permJson = (role != null && role.getPermissions() != null && !role.getPermissions().trim().isEmpty())
                ? role.getPermissions()
                : getDefaultPermissionsForCode(roleCode);
        try {
            return objectMapper.readValue(permJson, STRING_LIST_TYPE);
        } catch (Exception e) {
            return List.of("/dashboard", "/ticket-list", "/ticket-create", "/data-query");
        }
    }

    private String validateRoleCode(String roleCode) {
        if (roleCode == null || !SAFE_ROLE_CODE.matcher(roleCode.trim()).matches()) {
            throw new BusinessException("A0400", "非法角色编码格式");
        }
        return roleCode.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * S6/S12: 数据库物理分页查询指定角色成员，返回脱敏用户摘要 DTO
     */
    public PageResultDTO<SysUserDTO> getRoleUsers(String roleCode, String keyword, int page, int size) {
        String safeCode = validateRoleCode(roleCode);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size > 0 ? size : 10, MAX_PAGE_SIZE));

        String tokenRegex = "(^|[^A-Za-z0-9_])" + safeCode + "([^A-Za-z0-9_]|$)";
        QueryWrapper<SysUser> qw = new QueryWrapper<SysUser>()
                .apply("role REGEXP {0}", tokenRegex)
                .orderByDesc("id");
        applyKeywordFilter(qw, keyword);

        Page<SysUser> mpPage = new Page<>(safePage, safeSize);
        sysUserMapper.selectPage(mpPage, qw);

        List<SysUserDTO> dtos = userDisplayNameService.formatUserSummaryList(mpPage.getRecords());
        return PageResultDTO.of(dtos, mpPage.getTotal(), mpPage.getCurrent(), mpPage.getSize());
    }

    /**
     * S6/S12: 数据库物理分页查询可分配角色候选人，返回脱敏用户摘要 DTO
     */
    public PageResultDTO<SysUserDTO> getCandidateUsersForRole(String roleCode, String keyword, int page, int size) {
        String safeCode = validateRoleCode(roleCode);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size > 0 ? size : 10, MAX_PAGE_SIZE));

        String tokenRegex = "(^|[^A-Za-z0-9_])" + safeCode + "([^A-Za-z0-9_]|$)";
        QueryWrapper<SysUser> qw = new QueryWrapper<SysUser>()
                .apply("(role IS NULL OR role = '' OR role NOT REGEXP {0})", tokenRegex)
                .orderByDesc("id");
        applyKeywordFilter(qw, keyword);

        Page<SysUser> mpPage = new Page<>(safePage, safeSize);
        sysUserMapper.selectPage(mpPage, qw);

        List<SysUserDTO> dtos = userDisplayNameService.formatUserSummaryList(mpPage.getRecords());
        return PageResultDTO.of(dtos, mpPage.getTotal(), mpPage.getCurrent(), mpPage.getSize());
    }

    private void applyKeywordFilter(QueryWrapper<SysUser> qw, String keyword) {
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            qw.and(w -> w.like("username", kw)
                    .or().like("real_name", kw)
                    .or().like("resource_group", kw)
                    .or().like("department", kw));
        }
    }

    private void ensureRoleColumnSize() {
        try { jdbcTemplate.execute("ALTER TABLE sys_user MODIFY COLUMN role VARCHAR(1000)"); } catch (Exception ignored) {}
    }

    public void addUsersToRole(String roleCode, List<?> userIds) {
        if (userIds == null || userIds.isEmpty()) return;
        String safeCode = validateRoleCode(roleCode);
        ensureRoleColumnSize();
        Set<Long> validUserIds = parseUserIds(userIds);
        if (validUserIds.isEmpty()) return;

        List<SysUser> fetchedUsers = sysUserMapper.selectBatchIds(validUserIds);
        if (fetchedUsers == null) return;
        for (SysUser user : fetchedUsers) {
            if (user == null) continue;
            List<String> roles = new ArrayList<>(userDisplayNameService.parseRoles(user.getRole()));
            if (!roles.contains(safeCode)) {
                roles.add(safeCode);
                if (triadComplianceService != null) {
                    triadComplianceService.validateRoleAssignment(String.join(",", roles));
                }
                try {
                    user.setRole(objectMapper.writeValueAsString(roles));
                } catch (Exception e) {
                    user.setRole(String.join(",", roles));
                }
                sysUserMapper.updateById(user);
            }
        }
    }

    public void removeUsersFromRole(String roleCode, List<?> userIds) {
        if (userIds == null || userIds.isEmpty()) return;
        String safeCode = validateRoleCode(roleCode);
        ensureRoleColumnSize();
        Set<Long> validUserIds = parseUserIds(userIds);
        if (validUserIds.isEmpty()) return;

        List<SysUser> fetchedUsers = sysUserMapper.selectBatchIds(validUserIds);
        if (fetchedUsers == null) return;
        for (SysUser user : fetchedUsers) {
            if (user == null) continue;
            List<String> roles = new ArrayList<>(userDisplayNameService.parseRoles(user.getRole()));
            roles.remove(safeCode);
            if (roles.isEmpty()) {
                roles.add("DEV");
            }
            try {
                user.setRole(objectMapper.writeValueAsString(roles));
            } catch (Exception e) {
                user.setRole(String.join(",", roles));
            }
            sysUserMapper.updateById(user);
        }
    }

    private Set<Long> parseUserIds(List<?> userIds) {
        Set<Long> valid = new LinkedHashSet<>();
        for (Object raw : userIds) {
            if (raw instanceof Number num) {
                valid.add(num.longValue());
            } else if (raw != null) {
                try { valid.add(Long.parseLong(raw.toString().trim())); } catch (Exception ignored) {}
            }
        }
        return valid;
    }
}
