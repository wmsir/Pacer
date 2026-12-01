package com.wmdb.config;

/**
 * 租户上下文持有者
 * <p>
 * 使用普通 ThreadLocal（而非 InheritableThreadLocal）严格隔离当前线程租户标识，
 * 避免线程池复用或派生后台线程导致的跨租户污染；异步线程通过显式 TaskDecorator 透传并在 finally 中无条件清理。
 * </p>
 *
 * @author wm
 */
public class TenantContextHolder {

    private static final ThreadLocal<String> CONTEXT = new ThreadLocal<>();

    public static void setTenantId(String tenantId) {
        if (tenantId == null || tenantId.isEmpty()) {
            CONTEXT.remove();
        } else {
            CONTEXT.set(tenantId);
        }
    }

    /**
     * 获取当前线程原始可空租户标识（不回退默认值），供异步 TaskDecorator 精准捕获提交线程上下文
     */
    public static String peekTenantId() {
        return CONTEXT.get();
    }

    public static String getTenantId() {
        String id = CONTEXT.get();
        return (id != null && !id.isEmpty()) ? id : "1";
    }

    public static void clear() {
        CONTEXT.remove();
    }
}
