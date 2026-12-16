package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.AiUsageQuotaMapper;
import com.wmdb.model.AiUsageQuota;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AI 助手按人每日调用配额与成本控制服务（F9）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiQuotaService {

    private final AiUsageQuotaMapper quotaMapper;
    private final PrivilegeGuard privilegeGuard;

    @Value("${wmdb.ai.daily-quota-per-user:50}")
    private int defaultDailyLimit = 50;

    @Value("${wmdb.ai.admin-daily-quota:500}")
    private int adminDailyLimit = 500;

    public int resolveDailyLimit(SysUser user) {
        if (user != null && privilegeGuard != null && privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA")) {
            return Math.max(1, adminDailyLimit);
        }
        return Math.max(1, defaultDailyLimit);
    }

    public Map<String, Object> getQuotaStatus(SysUser user) {
        String username = user != null ? user.getUsername() : "anonymous";
        String today = LocalDate.now().toString();
        int limit = resolveDailyLimit(user);
        int used = 0;
        try {
            AiUsageQuota row = quotaMapper.selectOne(new QueryWrapper<AiUsageQuota>()
                    .eq("username", username).eq("usage_date", today).last("LIMIT 1"));
            if (row != null && row.getCallCount() != null) {
                used = row.getCallCount();
            }
        } catch (Exception e) {
            log.debug("Read AI quota skipped: {}", e.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("username", username);
        out.put("date", today);
        out.put("usedToday", used);
        out.put("dailyLimit", limit);
        out.put("remaining", Math.max(0, limit - used));
        return out;
    }

    /**
     * 校验并扣减当前用户今日 1 次 AI 调用配额；超限时直接拦截提示。
     */
    public synchronized Map<String, Object> consumeOrThrow(SysUser user) {
        if (user == null || user.getUsername() == null) {
            return Map.of("usedToday", 0, "dailyLimit", defaultDailyLimit, "remaining", defaultDailyLimit);
        }
        String username = user.getUsername();
        String today = LocalDate.now().toString();
        int limit = resolveDailyLimit(user);

        AiUsageQuota row = quotaMapper.selectOne(new QueryWrapper<AiUsageQuota>()
                .eq("username", username).eq("usage_date", today).last("LIMIT 1"));
        int current = (row != null && row.getCallCount() != null) ? row.getCallCount() : 0;
        if (current >= limit) {
            throw new BusinessException("A0429",
                    "您今日 AI 助手调用次数已达上限（" + current + "/" + limit + " 次），配额将于次日 00:00 自动重置。如需提额请联系管理员。");
        }
        if (row == null) {
            row = AiUsageQuota.builder()
                    .tenantId(resolveTenant())
                    .username(username)
                    .usageDate(today)
                    .callCount(1)
                    .updatedAt(new Date())
                    .build();
            quotaMapper.insert(row);
        } else {
            row.setCallCount(current + 1);
            row.setUpdatedAt(new Date());
            quotaMapper.updateById(row);
        }
        int newUsed = current + 1;
        return Map.of(
                "username", username,
                "date", today,
                "usedToday", newUsed,
                "dailyLimit", limit,
                "remaining", Math.max(0, limit - newUsed)
        );
    }

    private String resolveTenant() {
        String t = TenantContextHolder.getTenantId();
        return (t == null || t.isBlank() || "public".equalsIgnoreCase(t)) ? "1" : t.trim();
    }
}
