package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.SysUser;
import com.wmdb.model.SysUserDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 用户显示名称与同名同姓智能消歧服务
 * <p>
 * 1. 使用单次 SQL IN (...) GROUP BY 批量统计重名频次，消除 N+1 查询；
 * 2. 复用 Spring 单例 ObjectMapper 解析 JSON 数组；
 * 3. 提供脱敏摘要 DTO 构造器供角色成员列表使用，避免泄露身份证号/原始手机号等敏感 PII。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserDisplayNameService {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final SysUserMapper sysUserMapper;
    private final ObjectMapper objectMapper;

    public String getDisplayName(SysUser user) {
        if (user == null) {
            return "";
        }
        String realName = user.getRealName();
        if (realName == null || realName.trim().isEmpty()) {
            return user.getUsername() != null ? user.getUsername() : (user.getIdCard() != null ? user.getIdCard() : "未知用户");
        }
        realName = realName.trim();

        Long count = sysUserMapper.selectCount(new QueryWrapper<SysUser>().eq("real_name", realName));
        if (count == null || count <= 1) {
            return realName;
        }
        return formatDisambiguationSuffix(realName, user.getIdCard(), user.getPhone(), user.getUsername());
    }

    /**
     * 批量统计真实姓名在全库的出现次数（单次 IN (...) GROUP BY 查询，消除 N+1）
     */
    public Map<String, Long> batchCountRealNames(Collection<SysUser> userList) {
        if (userList == null || userList.isEmpty()) {
            return Collections.emptyMap();
        }
        Set<String> distinctNames = new LinkedHashSet<>();
        for (SysUser u : userList) {
            if (u != null && u.getRealName() != null && !u.getRealName().trim().isEmpty()) {
                distinctNames.add(u.getRealName().trim());
            }
        }
        if (distinctNames.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Long> counts = new HashMap<>();
        try {
            List<Map<String, Object>> rows = sysUserMapper.selectMaps(new QueryWrapper<SysUser>()
                    .select("real_name", "COUNT(*) AS cnt")
                    .in("real_name", distinctNames)
                    .groupBy("real_name"));
            if (rows != null) {
                for (Map<String, Object> row : rows) {
                    Object nameObj = row.get("real_name");
                    if (nameObj == null) nameObj = row.get("REAL_NAME");
                    Object cntObj = row.get("cnt");
                    if (cntObj == null) cntObj = row.get("CNT");
                    if (nameObj != null && cntObj instanceof Number n) {
                        counts.put(nameObj.toString().trim(), n.longValue());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Batch real_name count failed, falling back to local counts: {}", e.getMessage());
            for (SysUser u : userList) {
                if (u != null && u.getRealName() != null && !u.getRealName().trim().isEmpty()) {
                    counts.merge(u.getRealName().trim(), 1L, Long::sum);
                }
            }
        }
        return counts;
    }

    public List<SysUserDTO> formatUserList(List<SysUser> userList) {
        if (userList == null || userList.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, Long> sameNameMap = batchCountRealNames(userList);

        return userList.stream().map(u -> {
            String realName = u.getRealName() != null ? u.getRealName().trim() : "";
            String displayName = resolveDisplayNameWithMap(u, sameNameMap);
            List<String> rgs = parseResourceGroups(u.getResourceGroup());
            List<String> roleList = parseRoles(u.getRole());
            List<String> customPerms = parsePermissions(u.getPermissions());

            return SysUserDTO.builder()
                    .id(u.getId())
                    .tenantId(u.getTenantId())
                    .username(u.getUsername())
                    .realName(u.getRealName())
                    .displayName(displayName)
                    .idCard(u.getIdCard())
                    .phone(u.getPhone())
                    .email(u.getEmail())
                    .role(String.join(", ", roleList))
                    .roles(roleList)
                    .resourceGroup(String.join(", ", rgs))
                    .resourceGroups(rgs)
                    .permissions(customPerms)
                    .customPermissions(customPerms)
                    .wechat(u.getWechat())
                    .workWechat(u.getWorkWechat())
                    .dingtalk(u.getDingtalk())
                    .feishu(u.getFeishu())
                    .department(u.getDepartment())
                    .jobNo(u.getJobNo())
                    .notificationPrefs(u.getNotificationPrefs())
                    .ticketDataScope(u.getTicketDataScope())
                    .status(u.getStatus())
                    .build();
        }).collect(Collectors.toList());
    }

    /**
     * S6: 脱敏用户摘要列表（隐藏身份证号、脱敏手机号与邮箱），供角色成员管理等视图返回
     */
    public List<SysUserDTO> formatUserSummaryList(List<SysUser> userList) {
        if (userList == null || userList.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, Long> sameNameMap = batchCountRealNames(userList);

        return userList.stream().map(u -> {
            String displayName = resolveDisplayNameWithMap(u, sameNameMap);
            List<String> rgs = parseResourceGroups(u.getResourceGroup());
            List<String> roleList = parseRoles(u.getRole());

            return SysUserDTO.builder()
                    .id(u.getId())
                    .tenantId(u.getTenantId())
                    .username(u.getUsername())
                    .realName(u.getRealName())
                    .displayName(displayName)
                    .idCard(null)
                    .phone(maskPhone(u.getPhone()))
                    .email(maskEmail(u.getEmail()))
                    .role(String.join(", ", roleList))
                    .roles(roleList)
                    .resourceGroup(String.join(", ", rgs))
                    .resourceGroups(rgs)
                    .department(u.getDepartment())
                    .jobNo(u.getJobNo())
                    .status(u.getStatus())
                    .build();
        }).collect(Collectors.toList());
    }

    public String resolveDisplayNameWithMap(SysUser u, Map<String, Long> sameNameMap) {
        if (u == null) return "";
        String realName = u.getRealName() != null ? u.getRealName().trim() : "";
        Long freq = sameNameMap.get(realName);
        if (freq != null && freq > 1) {
            return formatDisambiguationSuffix(realName, u.getIdCard(), u.getPhone(), u.getUsername());
        }
        if (!realName.isEmpty()) {
            return realName;
        }
        return u.getUsername() != null ? u.getUsername() : "未知用户";
    }

    public List<String> parseRoles(String raw) {
        List<String> list = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            list.add("DEV");
            return list;
        }
        String cleaned = raw.trim();
        if (cleaned.startsWith("[") && cleaned.endsWith("]")) {
            try {
                list = objectMapper.readValue(cleaned, STRING_LIST_TYPE);
                return list.isEmpty() ? List.of("DEV") : list;
            } catch (Exception ignored) {
                cleaned = cleaned.substring(1, cleaned.length() - 1);
            }
        }
        String[] parts = cleaned.split("[,，/]");
        for (String p : parts) {
            String item = p.replace("\"", "").replace("'", "").trim();
            if (!item.isEmpty() && !list.contains(item)) {
                list.add(item);
            }
        }
        return list.isEmpty() ? List.of("DEV") : list;
    }

    public List<String> parsePermissions(String raw) {
        List<String> list = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return list;
        }
        String cleaned = raw.trim();
        if (cleaned.startsWith("[") && cleaned.endsWith("]")) {
            try {
                return objectMapper.readValue(cleaned, STRING_LIST_TYPE);
            } catch (Exception ignored) {
                cleaned = cleaned.substring(1, cleaned.length() - 1);
            }
        }
        String[] parts = cleaned.split("[,，]");
        for (String p : parts) {
            String item = p.replace("\"", "").replace("'", "").trim();
            if (!item.isEmpty() && !list.contains(item)) {
                list.add(item);
            }
        }
        return list;
    }

    public List<String> parseResourceGroups(String raw) {
        List<String> list = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return list;
        }
        String cleaned = raw.trim();
        if (cleaned.startsWith("[") && cleaned.endsWith("]")) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        String[] parts = cleaned.split("[,，]");
        for (String p : parts) {
            String item = p.replace("\"", "").replace("'", "").trim();
            if (!item.isEmpty() && !list.contains(item)) {
                list.add(item);
            }
        }
        return list;
    }

    private String formatDisambiguationSuffix(String realName, String idCard, String phone, String username) {
        if (username != null && !username.trim().isEmpty()) {
            return realName + " (@" + username.trim() + ")";
        }
        if (phone != null && phone.trim().length() >= 4) {
            String trimmed = phone.trim();
            return realName + " (尾号: " + trimmed.substring(trimmed.length() - 4) + ")";
        }
        return realName;
    }

    private static String maskPhone(String phone) {
        if (phone == null || phone.trim().length() < 7) return null;
        String p = phone.trim();
        return p.substring(0, 3) + "****" + p.substring(p.length() - 4);
    }

    private static String maskEmail(String email) {
        if (email == null || !email.contains("@")) return null;
        String e = email.trim();
        int at = e.indexOf('@');
        if (at <= 1) return "*" + e.substring(at);
        return e.charAt(0) + "***" + e.substring(at);
    }
}
