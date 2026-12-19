package com.wmdb.service;

import com.wmdb.utils.DeployEnv;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证非生产环境（DEV / SIT / UAT / TEST / LOCAL）免审留痕策略：
 * 1. SIT / UAT 等非生产环境支持配置默认审核通过并留痕；
 * 2. PROD / PRE / STAGE 永远被严格拦截，无法进入免审环境列表。
 */
class NonProdGovernancePolicyTest {

    @Test
    void sanitizeAlwaysStripsProdAndPreEnvironments() {
        SystemConfigService.NonProdGovernancePolicyDTO base = SystemConfigService.buildDefaultNonProdPolicy();
        SystemConfigService.NonProdGovernancePolicyDTO incoming = SystemConfigService.NonProdGovernancePolicyDTO.builder()
                .autoApproveNonProdEnabled(true)
                .recordClientChangesEnabled(true)
                .recordOnlyMode(true)
                .blockOnAuditError(true)
                .autoApproveEnvs(List.of("sit", "UAT", "PROD", "PRE", "STAGE", "dev", "invalid"))
                .defaultReasonTemplate("[{env}] 自动变更 {tables}")
                .build();

        SystemConfigService.NonProdGovernancePolicyDTO clean = SystemConfigService.sanitizeNonProdPolicy(incoming, base);
        assertTrue(clean.getAutoApproveNonProdEnabled());
        assertTrue(clean.getRecordOnlyMode());
        assertEquals(List.of("SIT", "UAT", "DEV"), clean.getAutoApproveEnvs());
        assertFalse(clean.getAutoApproveEnvs().contains("PROD"));
        assertFalse(clean.getAutoApproveEnvs().contains("PRE"));
        assertFalse(clean.getAutoApproveEnvs().contains("STAGE"));
    }

    @Test
    void policyDecisionsRespectEnvsAndNeverAllowProd() {
        SystemConfigService svc = new SystemConfigService();
        // 默认开启客户端非生产留痕，关闭全局强覆盖（兼容模板级开关）
        assertFalse(svc.isGlobalNonProdAutoApprove("SIT"));
        assertTrue(svc.isNonProdRecordAllowed("SIT"));
        assertTrue(svc.isNonProdRecordAllowed("UAT"));
        assertTrue(svc.isNonProdRecordAllowed("DEV"));
        assertTrue(svc.isNonProdRecordAllowed("TEST"));
        assertFalse(svc.isNonProdRecordAllowed("PROD"));
        assertFalse(svc.isNonProdRecordAllowed("PRE"));
        assertFalse(svc.isNonProdRecordAllowed(""));
        assertFalse(svc.isNonProdRecordAllowed(null));

        // 管理员开启全局非生产免审后，SIT/UAT 生效，PROD 仍为 false
        SystemConfigService.NonProdGovernancePolicyDTO updated = SystemConfigService.sanitizeNonProdPolicy(
                SystemConfigService.NonProdGovernancePolicyDTO.builder()
                        .autoApproveNonProdEnabled(true)
                        .recordClientChangesEnabled(true)
                        .recordOnlyMode(true)
                        .autoApproveEnvs(List.of("SIT", "UAT", "PROD"))
                        .build(),
                svc.getNonProdPolicy()
        );
        assertEquals(List.of("SIT", "UAT"), updated.getAutoApproveEnvs());
        assertTrue(DeployEnv.isNonProd("SIT"));
        assertTrue(DeployEnv.isNonProd("UAT"));
        assertFalse(DeployEnv.isNonProd("PROD"));
    }
}
