package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.io.File;

/**
 * 平台品牌白标与公开注册策略配置服务（B15 / B22 / U2 / U3）
 * <p>
 * 支持通过环境变量或管理员在「系统设置」在线动态修改产品名称、企业名称、官网、客服邮箱、
 * 前端访问基址以及是否开放员工自助注册，彻底消除面向客户的硬编码域名与品牌名。
 * </p>
 */
@Slf4j
@Service
public class BrandingService {

    private static final String CONFIG_FILE_PATH = "config/branding_config.json";

    private final ObjectMapper objectMapper;

    @Value("${wmdb.branding.product-name:稳骥 Pacer}")
    private String defaultProductName = "稳骥 Pacer";

    @Value("${wmdb.branding.desktop-app-name:Pacer Studio}")
    private String defaultDesktopAppName = "Pacer Studio";

    @Value("${wmdb.branding.company-name:稳骥 Pacer 企业数据库治理平台}")
    private String defaultCompanyName = "稳骥 Pacer 企业数据库治理平台";

    @Value("${wmdb.branding.website:}")
    private String defaultWebsite = "";

    @Value("${wmdb.branding.support-email:}")
    private String defaultSupportEmail = "";

    @Value("${wmdb.branding.frontend-base-url:http://localhost:5173}")
    private String defaultFrontendBaseUrl = "http://localhost:5173";

    @Value("${wmdb.branding.icp-record:}")
    private String defaultIcpRecord = "";

    @Value("${wmdb.auth.allow-self-register:false}")
    private boolean defaultAllowSelfRegister = false;

    @Value("${wmdb.auth.allow-self-delete-account:false}")
    private boolean defaultAllowSelfDeleteAccount = false;

    @Value("${wmdb.security.air-gapped-mode:false}")
    private boolean defaultAirGappedMode = false;

    @Value("${wmdb.security.local-workbench-require-auth:false}")
    private boolean defaultLocalWorkbenchRequireAuth = false;

    private volatile BrandingConfig currentConfig;

    public BrandingService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void init() {
        this.currentConfig = loadOrBuildDefault();
    }

    public BrandingConfig getBranding() {
        BrandingConfig cfg = this.currentConfig;
        if (cfg == null) {
            cfg = loadOrBuildDefault();
            this.currentConfig = cfg;
        }
        return cfg;
    }

    public synchronized BrandingConfig updateBranding(BrandingConfig incoming) {
        if (incoming == null) {
            return getBranding();
        }
        BrandingConfig base = getBranding();
        BrandingConfig updated = BrandingConfig.builder()
                .productName(nonBlankOr(incoming.getProductName(), base.getProductName(), "稳骥 Pacer"))
                .desktopAppName(nonBlankOr(incoming.getDesktopAppName(), base.getDesktopAppName(), "Pacer Studio"))
                .companyName(nonBlankOr(incoming.getCompanyName(), base.getCompanyName(), "稳骥 Pacer 企业数据库治理平台"))
                .website(incoming.getWebsite() != null ? incoming.getWebsite().trim() : safeStr(base.getWebsite()))
                .supportEmail(incoming.getSupportEmail() != null ? incoming.getSupportEmail().trim() : safeStr(base.getSupportEmail()))
                .frontendBaseUrl(normalizeBaseUrl(incoming.getFrontendBaseUrl() != null ? incoming.getFrontendBaseUrl() : base.getFrontendBaseUrl()))
                .icpRecord(incoming.getIcpRecord() != null ? incoming.getIcpRecord().trim() : safeStr(base.getIcpRecord()))
                .allowSelfRegister(incoming.getAllowSelfRegister() != null ? incoming.getAllowSelfRegister() : Boolean.TRUE.equals(base.getAllowSelfRegister()))
                .allowSelfDeleteAccount(defaultAllowSelfDeleteAccount)
                .airGappedMode(defaultAirGappedMode)
                .localWorkbenchRequireAuth(defaultLocalWorkbenchRequireAuth)
                .build();
        this.currentConfig = updated;
        persist(updated);
        log.info("[Branding] 平台品牌与注册配置已更新: productName={}, allowSelfRegister={}",
                updated.getProductName(), updated.getAllowSelfRegister());
        return updated;
    }

    public String getProductName() {
        String name = getBranding().getProductName();
        return (name != null && !name.isBlank()) ? name : "稳骥 Pacer";
    }

    public String getFrontendBaseUrl() {
        String url = getBranding().getFrontendBaseUrl();
        return normalizeBaseUrl(url);
    }

    public boolean isAllowSelfRegister() {
        return Boolean.TRUE.equals(getBranding().getAllowSelfRegister());
    }

    public boolean isAllowSelfDeleteAccount() {
        return defaultAllowSelfDeleteAccount;
    }

    public boolean isAirGappedMode() {
        return defaultAirGappedMode;
    }

    public boolean isLocalWorkbenchRequireAuth() {
        return defaultLocalWorkbenchRequireAuth;
    }

    private BrandingConfig loadOrBuildDefault() {
        File file = new File(CONFIG_FILE_PATH);
        if (file.exists()) {
            try {
                BrandingConfig loaded = objectMapper.readValue(file, BrandingConfig.class);
                if (loaded != null) {
                    if (loaded.getProductName() == null || loaded.getProductName().isBlank()) {
                        loaded.setProductName(defaultProductName);
                    }
                    if (loaded.getDesktopAppName() == null || loaded.getDesktopAppName().isBlank()) {
                        loaded.setDesktopAppName(defaultDesktopAppName);
                    }
                    if (loaded.getCompanyName() == null || loaded.getCompanyName().isBlank()) {
                        loaded.setCompanyName(defaultCompanyName);
                    }
                    if (loaded.getFrontendBaseUrl() == null || loaded.getFrontendBaseUrl().isBlank()) {
                        loaded.setFrontendBaseUrl(normalizeBaseUrl(defaultFrontendBaseUrl));
                    }
                    if (loaded.getAllowSelfRegister() == null) {
                        loaded.setAllowSelfRegister(defaultAllowSelfRegister);
                    }
                    loaded.setAllowSelfDeleteAccount(defaultAllowSelfDeleteAccount);
                    loaded.setAirGappedMode(defaultAirGappedMode);
                    loaded.setLocalWorkbenchRequireAuth(defaultLocalWorkbenchRequireAuth);
                    return loaded;
                }
            } catch (Exception e) {
                log.warn("[Branding] 读取品牌配置文件失败，回退默认配置: {}", e.getMessage());
            }
        }
        return BrandingConfig.builder()
                .productName(defaultProductName)
                .desktopAppName(defaultDesktopAppName)
                .companyName(defaultCompanyName)
                .website(safeStr(defaultWebsite))
                .supportEmail(safeStr(defaultSupportEmail))
                .frontendBaseUrl(normalizeBaseUrl(defaultFrontendBaseUrl))
                .icpRecord(safeStr(defaultIcpRecord))
                .allowSelfRegister(defaultAllowSelfRegister)
                .allowSelfDeleteAccount(defaultAllowSelfDeleteAccount)
                .airGappedMode(defaultAirGappedMode)
                .localWorkbenchRequireAuth(defaultLocalWorkbenchRequireAuth)
                .build();
    }

    private void persist(BrandingConfig config) {
        try {
            File file = new File(CONFIG_FILE_PATH);
            File dir = file.getParentFile();
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
            }
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(file, config);
        } catch (Exception e) {
            log.warn("[Branding] 持久化品牌配置失败: {}", e.getMessage());
        }
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return "http://localhost:5173";
        }
        return raw.trim().replaceAll("/+$", "");
    }

    private static String nonBlankOr(String primary, String secondary, String fallback) {
        if (primary != null && !primary.isBlank()) return primary.trim();
        if (secondary != null && !secondary.isBlank()) return secondary.trim();
        return fallback;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BrandingConfig {
        private String productName;
        private String desktopAppName;
        private String companyName;
        private String website;
        private String supportEmail;
        private String frontendBaseUrl;
        private String icpRecord;
        private Boolean allowSelfRegister;
        private Boolean allowSelfDeleteAccount;
        private Boolean airGappedMode;
        private Boolean localWorkbenchRequireAuth;
    }
}
