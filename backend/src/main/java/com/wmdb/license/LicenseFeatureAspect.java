package com.wmdb.license;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.stereotype.Component;

/**
 * 拦截 {@link RequiresFeature}，方法上的注解优先于类上的注解。
 */
@Aspect
@Component
public class LicenseFeatureAspect {

    private final LicenseService licenseService;

    public LicenseFeatureAspect(LicenseService licenseService) {
        this.licenseService = licenseService;
    }

    @Around("@within(com.wmdb.license.RequiresFeature) || @annotation(com.wmdb.license.RequiresFeature)")
    public Object around(ProceedingJoinPoint pjp) throws Throwable {
        MethodSignature signature = (MethodSignature) pjp.getSignature();
        RequiresFeature annotation = AnnotationUtils.findAnnotation(signature.getMethod(), RequiresFeature.class);
        if (annotation == null) {
            annotation = AnnotationUtils.findAnnotation(pjp.getTarget().getClass(), RequiresFeature.class);
        }
        if (annotation != null) {
            licenseService.requireFeature(annotation.value());
        }
        return pjp.proceed();
    }
}
