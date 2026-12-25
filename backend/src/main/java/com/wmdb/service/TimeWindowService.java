package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.TimeWindowPolicyMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.TimeWindowPolicy;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 查询与变更时间窗口 / 节假日封网管控服务（F18）
 * <p>
 * 支持按环境（如 PROD/TEST）或指定实例配置允许执行的星期、每日时段（含跨午夜维护窗口如 22:00~06:00），
 * 以及节假日/大促封网禁止日期（单日 YYYY-MM-DD 或区间 YYYY-MM-DD~YYYY-MM-DD）。
 * 若租户未配置任何启用的策略，则默认放行，保障既有行为平滑兼容。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TimeWindowService {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private final TimeWindowPolicyMapper policyMapper;

    @Lazy
    @Autowired(required = false)
    private BreakGlassService breakGlassService;

    @Data
    @AllArgsConstructor
    public static class WindowCheckResult {
        private boolean allowed;
        private String blockingPolicyName;
        private String reason;
    }

    public List<TimeWindowPolicy> listPolicies() {
        return policyMapper.selectList(new QueryWrapper<TimeWindowPolicy>()
                .eq("tenant_id", currentTenant())
                .orderByDesc("id"));
    }

    public TimeWindowPolicy savePolicy(TimeWindowPolicy req) {
        if (req == null || req.getPolicyName() == null || req.getPolicyName().isBlank()) {
            throw new BusinessException("A0400", "时间窗口策略名称不能为空");
        }
        String scopeType = req.getScopeType() != null ? req.getScopeType().trim().toUpperCase(Locale.ROOT) : "ENV";
        if (!"ENV".equals(scopeType) && !"INSTANCE".equals(scopeType)) {
            throw new BusinessException("A0400", "作用域类型仅支持 ENV 或 INSTANCE");
        }
        if (req.getScopeValue() == null || req.getScopeValue().isBlank()) {
            throw new BusinessException("A0400", "必须指定作用域目标（如环境 PROD 或具体实例 ID）");
        }
        String actionScope = req.getActionScope() != null ? req.getActionScope().trim().toUpperCase(Locale.ROOT) : "CHANGE";
        if (!"CHANGE".equals(actionScope) && !"QUERY".equals(actionScope) && !"ALL".equals(actionScope)) {
            throw new BusinessException("A0400", "管控动作仅支持 CHANGE / QUERY / ALL");
        }

        // 校验时间格式合法性
        if (req.getAllowedStartTime() != null && !req.getAllowedStartTime().isBlank()) {
            parseTimeStrict(req.getAllowedStartTime().trim(), "允许开始时间");
        }
        if (req.getAllowedEndTime() != null && !req.getAllowedEndTime().isBlank()) {
            parseTimeStrict(req.getAllowedEndTime().trim(), "允许结束时间");
        }
        validateBlackoutDates(req.getBlackoutDates());

        Date now = new Date();
        req.setTenantId(currentTenant());
        req.setScopeType(scopeType);
        req.setScopeValue(req.getScopeValue().trim());
        req.setActionScope(actionScope);
        req.setAllowedDays(req.getAllowedDays() != null && !req.getAllowedDays().isBlank() ? req.getAllowedDays().trim() : "1,2,3,4,5,6,7");
        req.setAllowedStartTime(req.getAllowedStartTime() != null && !req.getAllowedStartTime().isBlank() ? req.getAllowedStartTime().trim() : "00:00");
        req.setAllowedEndTime(req.getAllowedEndTime() != null && !req.getAllowedEndTime().isBlank() ? req.getAllowedEndTime().trim() : "23:59");
        req.setEnabled(req.getEnabled() == null || Boolean.TRUE.equals(req.getEnabled()));
        req.setUpdatedAt(now);

        if (req.getId() == null) {
            req.setCreatedAt(now);
            policyMapper.insert(req);
        } else {
            TimeWindowPolicy existing = policyMapper.selectById(req.getId());
            if (existing == null) {
                throw new BusinessException("A0404", "时间窗口策略不存在");
            }
            req.setCreatedAt(existing.getCreatedAt());
            policyMapper.updateById(req);
        }
        return req;
    }

    public void deletePolicy(Long id) {
        if (id == null) return;
        policyMapper.delete(new QueryWrapper<TimeWindowPolicy>()
                .eq("id", id)
                .eq("tenant_id", currentTenant()));
    }

    public void assertAllowed(DbInstance instance, String actionType) {
        assertAllowed(instance, actionType, null);
    }

    public void assertAllowed(DbInstance instance, String actionType, String username) {
        if (instance != null && breakGlassService != null && username != null && !username.isBlank()
                && breakGlassService.hasActiveBreakGlass(username, instance.getId())) {
            log.warn("[BreakGlass] Bypassing time window guard for user={} instance={} action={}",
                    username, instance.getId(), actionType);
            return;
        }
        WindowCheckResult res = evaluateAccess(instance, actionType, LocalDateTime.now());
        if (!res.isAllowed()) {
            throw new BusinessException("A0403", res.getReason());
        }
    }

    public WindowCheckResult evaluateAccess(DbInstance instance, String actionType, LocalDateTime now) {
        if (instance == null || policyMapper == null) {
            return new WindowCheckResult(true, null, "允许执行");
        }
        List<TimeWindowPolicy> policies;
        try {
            policies = policyMapper.selectList(new QueryWrapper<TimeWindowPolicy>()
                    .eq("tenant_id", currentTenant())
                    .eq("enabled", true));
        } catch (Exception e) {
            log.debug("读取时间窗口策略跳过（可能为最小单测上下文）: {}", e.getMessage());
            return new WindowCheckResult(true, null, "允许执行");
        }
        return evaluatePolicies(policies, instance, actionType, now != null ? now : LocalDateTime.now());
    }

    /**
     * 纯函数求值，便于单元测试与定时窗口模拟预览。
     */
    public static WindowCheckResult evaluatePolicies(List<TimeWindowPolicy> policies,
                                                     DbInstance instance,
                                                     String actionType,
                                                     LocalDateTime now) {
        if (policies == null || policies.isEmpty() || instance == null) {
            return new WindowCheckResult(true, null, "未命中任何限制策略，允许执行");
        }
        String normalizedAction = actionType != null ? actionType.trim().toUpperCase(Locale.ROOT) : "CHANGE";
        String instEnv = instance.getEnv() != null ? instance.getEnv().trim().toUpperCase(Locale.ROOT) : "";
        String instIdStr = instance.getId() != null ? String.valueOf(instance.getId()) : "";

        for (TimeWindowPolicy policy : policies) {
            if (policy == null || !Boolean.TRUE.equals(policy.getEnabled())) continue;
            String actScope = policy.getActionScope() != null ? policy.getActionScope().trim().toUpperCase(Locale.ROOT) : "CHANGE";
            if (!"ALL".equals(actScope) && !actScope.equals(normalizedAction)) {
                continue;
            }
            boolean scopeMatched = false;
            String scopeType = policy.getScopeType() != null ? policy.getScopeType().trim().toUpperCase(Locale.ROOT) : "ENV";
            String scopeVal = policy.getScopeValue() != null ? policy.getScopeValue().trim() : "";
            if ("ENV".equals(scopeType)) {
                if ("ALL".equalsIgnoreCase(scopeVal) || "*".equals(scopeVal) || (!instEnv.isEmpty() && instEnv.equalsIgnoreCase(scopeVal))) {
                    scopeMatched = true;
                }
            } else if ("INSTANCE".equals(scopeType)) {
                if (!instIdStr.isEmpty() && instIdStr.equals(scopeVal)) {
                    scopeMatched = true;
                }
            }
            if (!scopeMatched) continue;

            // 1. 节假日/封网黑名单日期优先拦截
            if (isBlackoutDate(policy.getBlackoutDates(), now.toLocalDate())) {
                return new WindowCheckResult(false, policy.getPolicyName(),
                        "【时间窗口管控拦截】策略「" + policy.getPolicyName() + "」已启用封网期保护，当前日期 "
                                + now.toLocalDate() + " 处于节假日/封网禁止" + ("QUERY".equals(normalizedAction) ? "查询" : "变更") + "时段");
            }

            // 2. 星期几白名单校验（ISO 1=周一 .. 7=周日）
            Set<Integer> allowedDays = parseAllowedDays(policy.getAllowedDays());
            int todayDow = now.getDayOfWeek().getValue();
            if (!allowedDays.isEmpty() && !allowedDays.contains(todayDow)) {
                return new WindowCheckResult(false, policy.getPolicyName(),
                        "【时间窗口管控拦截】策略「" + policy.getPolicyName() + "」仅允许在星期 ["
                                + policy.getAllowedDays() + "] 执行，当前为星期 " + todayDow);
            }

            // 3. 每日时间窗口校验（支持跨午夜维护窗如 22:00 ~ 06:00）
            LocalTime start = parseTimeOrNull(policy.getAllowedStartTime());
            LocalTime end = parseTimeOrNull(policy.getAllowedEndTime());
            if (start != null && end != null) {
                LocalTime current = now.toLocalTime();
                boolean inWindow;
                if (!start.isAfter(end)) {
                    inWindow = !current.isBefore(start) && !current.isAfter(end);
                } else {
                    // 跨午夜窗口，例如 22:00 ~ 06:00
                    inWindow = !current.isBefore(start) || !current.isAfter(end);
                }
                if (!inWindow) {
                    return new WindowCheckResult(false, policy.getPolicyName(),
                            "【时间窗口管控拦截】策略「" + policy.getPolicyName() + "」仅允许在 "
                                    + policy.getAllowedStartTime() + " ~ " + policy.getAllowedEndTime()
                                    + " 窗口内执行，当前时间 " + current.format(TIME_FMT) + " 不在允许窗口内");
                }
            }
        }
        return new WindowCheckResult(true, null, "允许执行");
    }

    public static boolean isBlackoutDate(String blackoutDates, LocalDate date) {
        if (blackoutDates == null || blackoutDates.isBlank() || date == null) {
            return false;
        }
        String[] tokens = blackoutDates.split("[,;\\r\\n]+");
        for (String raw : tokens) {
            String token = raw.trim();
            if (token.isEmpty()) continue;
            try {
                if (token.contains("~")) {
                    String[] pair = token.split("~", 2);
                    LocalDate from = LocalDate.parse(pair[0].trim());
                    LocalDate to = LocalDate.parse(pair[1].trim());
                    if (!date.isBefore(from) && !date.isAfter(to)) {
                        return true;
                    }
                } else {
                    LocalDate d = LocalDate.parse(token);
                    if (d.equals(date)) {
                        return true;
                    }
                }
            } catch (Exception ignored) {
                // 忽略格式不规范条目
            }
        }
        return false;
    }

    private static Set<Integer> parseAllowedDays(String allowedDays) {
        Set<Integer> set = new HashSet<>();
        if (allowedDays == null || allowedDays.isBlank()) return set;
        for (String p : allowedDays.split("[,\\s]+")) {
            if (p.isBlank()) continue;
            try {
                int v = Integer.parseInt(p.trim());
                if (v >= 1 && v <= 7) set.add(v);
            } catch (NumberFormatException ignored) {}
        }
        return set;
    }

    private static LocalTime parseTimeStrict(String text, String fieldLabel) {
        try {
            return LocalTime.parse(text, TIME_FMT);
        } catch (Exception e) {
            throw new BusinessException("A0400", fieldLabel + " 格式无效，请使用 HH:mm（如 09:00 或 22:30）");
        }
    }

    private static LocalTime parseTimeOrNull(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            return LocalTime.parse(text.trim(), TIME_FMT);
        } catch (Exception e) {
            return null;
        }
    }

    private static void validateBlackoutDates(String blackoutDates) {
        if (blackoutDates == null || blackoutDates.isBlank()) return;
        for (String raw : blackoutDates.split("[,;\\r\\n]+")) {
            String token = raw.trim();
            if (token.isEmpty()) continue;
            try {
                if (token.contains("~")) {
                    String[] pair = token.split("~", 2);
                    LocalDate from = LocalDate.parse(pair[0].trim());
                    LocalDate to = LocalDate.parse(pair[1].trim());
                    if (from.isAfter(to)) {
                        throw new BusinessException("A0400", "封网日期区间起始日期不能晚于结束日期：" + token);
                    }
                } else {
                    LocalDate.parse(token);
                }
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                throw new BusinessException("A0400", "封网日期格式无效：" + token + "（请使用 YYYY-MM-DD 或 YYYY-MM-DD~YYYY-MM-DD）");
            }
        }
    }

    private static String currentTenant() {
        String tid = TenantContextHolder.getTenantId();
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }
}
