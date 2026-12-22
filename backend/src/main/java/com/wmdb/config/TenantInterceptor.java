package com.wmdb.config;

import com.wmdb.model.SysUser;
import com.wmdb.security.JwtTokenResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 多租户上下文安全拦截器（P0 防跨租户 IDOR 加固）
 * <p>
 * 1. 强制从验签后的 SecurityContext 主体（SysUser / JWT Claims）绑定租户 ID，默认严禁信任客户端传入的 {@code X-Tenant-Id} 请求头；
 * 2. 仅当显式开启 {@code wmdb.security.allow-admin-tenant-header-switch=true} 时，才允许平台超级管理员按合法格式切换租户上下文；
 * 3. 在 afterCompletion 中无条件清理 ThreadLocal，杜绝 Tomcat 线程复用租户污染。
 * </p>
 */
@Component
public class TenantInterceptor implements HandlerInterceptor {

    private static final String TENANT_HEADER = "X-Tenant-Id";
    private static final String DEFAULT_TENANT = "1";
    private static final Pattern SAFE_TENANT_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,50}$");

    @Value("${wmdb.security.allow-admin-tenant-header-switch:false}")
    private boolean allowAdminTenantHeaderSwitch = false;

    public void setAllowAdminTenantHeaderSwitch(boolean allowAdminTenantHeaderSwitch) {
        this.allowAdminTenantHeaderSwitch = allowAdminTenantHeaderSwitch;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String headerTenant = request != null ? request.getHeader(TENANT_HEADER) : null;
        String resolvedTenant = resolveTenantIdFromSecurityContext(headerTenant);
        TenantContextHolder.setTenantId(resolvedTenant);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        TenantContextHolder.clear();
    }

    String resolveTenantIdFromSecurityContext(String headerTenant) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            // 未认证接口彻底忽略客户端 X-Tenant-Id，安全回落至服务端默认租户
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

        // P0 安全基线：默认严禁信任客户端 X-Tenant-Id 头；仅在显式开启超管多租户运维开关时允许 SUPER_ADMIN 切换
        if (allowAdminTenantHeaderSwitch
                && headerTenant != null && !headerTenant.trim().isEmpty()
                && !"public".equalsIgnoreCase(headerTenant.trim())) {
            String candidate = headerTenant.trim();
            if (SAFE_TENANT_PATTERN.matcher(candidate).matches() && isSuperAdmin(user)) {
                return candidate;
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
            if ("SUPER_ADMIN".equals(norm)) {
                return true;
            }
        }
        return false;
    }
}
