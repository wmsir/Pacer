package com.wmdb.config;

import com.wmdb.model.SysUser;
import com.wmdb.security.JwtTokenResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 多租户上下文安全拦截器
 * <p>
 * 1. 从已认证主体绑定租户 ID，不盲信外部伪造的 X-Tenant-Id 请求头（仅超级管理员可跨租户切换）；
 * 2. 在 afterCompletion 中无条件清理 ThreadLocal，杜绝异常导致的 Tomcat 复用线程租户污染。
 * </p>
 */
@Component
public class TenantInterceptor implements HandlerInterceptor {

    private static final String TENANT_HEADER = "X-Tenant-Id";
    private static final String DEFAULT_TENANT = "1";
    private static final Pattern SAFE_TENANT_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,50}$");

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String headerTenant = request.getHeader(TENANT_HEADER);
        String resolvedTenant = resolveTenantIdFromSecurityContext(headerTenant);
        TenantContextHolder.setTenantId(resolvedTenant);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        TenantContextHolder.clear();
    }

    private String resolveTenantIdFromSecurityContext(String headerTenant) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            // 未认证接口忽略客户端 X-Tenant-Id，安全回落至默认租户
            return DEFAULT_TENANT;
        }

        SysUser user = null;
        if (auth.getDetails() instanceof JwtTokenResolver.ResolvedPrincipal rp) {
            user = rp.getSysUser();
        }
        if (user == null) {
            return DEFAULT_TENANT;
        }

        String userTenant = (user.getTenantId() != null && !user.getTenantId().trim().isEmpty()
                && !"public".equalsIgnoreCase(user.getTenantId().trim()))
                ? user.getTenantId().trim()
                : DEFAULT_TENANT;

        if (headerTenant != null && !headerTenant.trim().isEmpty()
                && !"public".equalsIgnoreCase(headerTenant.trim())) {
            String candidate = headerTenant.trim();
            if (SAFE_TENANT_PATTERN.matcher(candidate).matches()) {
                if (candidate.equals(userTenant) || isSuperAdmin(user)) {
                    return candidate;
                }
            }
        }
        return userTenant;
    }

    private static boolean isSuperAdmin(SysUser user) {
        if (user == null || user.getRole() == null) {
            return false;
        }
        for (String tok : user.getRole().split("[,\\[\\]\\s\"']+")) {
            String norm = tok.trim().toUpperCase(Locale.ROOT);
            if ("ADMIN".equals(norm) || "SUPER_ADMIN".equals(norm)) {
                return true;
            }
        }
        return false;
    }
}
