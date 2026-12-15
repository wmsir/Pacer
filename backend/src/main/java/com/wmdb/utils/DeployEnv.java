package com.wmdb.utils;

import java.util.Locale;
import java.util.Set;

/**
 * 数据库实例部署环境判定。
 * <p>
 * 测试类环境（TEST / DEV / UAT / SIT / LOCAL）才允许审批流配置“测试环境自动通过并执行”；
 * 生产（PROD）、预发（STAGE / PRE）以及未识别或未填写的环境一律按生产对待，永远走人工审批。
 * </p>
 */
public final class DeployEnv {

    private static final Set<String> NON_PROD = Set.of("TEST", "DEV", "UAT", "SIT", "LOCAL");

    private DeployEnv() {
    }

    public static boolean isNonProd(String env) {
        if (env == null) {
            return false;
        }
        return NON_PROD.contains(env.trim().toUpperCase(Locale.ROOT));
    }
}
