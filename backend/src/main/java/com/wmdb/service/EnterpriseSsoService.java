package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.license.LicenseFeature;
import com.wmdb.license.LicenseService;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.SysUser;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JwtUtils;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.utils.BoundedTtlCache;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;

import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.directory.*;
import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 企业身份目录与单点登录服务（F4：LDAP/AD + OIDC 钉钉/企业微信/飞书/标准 OIDC）
 */
@Slf4j
@Service
public class EnterpriseSsoService {

    private static final String CONFIG_FILE = "config/enterprise_auth_config.json";
    private static final String MASK_PLACEHOLDER = "********";

    private final SysUserMapper sysUserMapper;
    private final JwtUtils jwtUtils;
    private final SysRoleService sysRoleService;
    private final ObjectMapper objectMapper;
    private final OutboundUrlValidator outboundUrlValidator;
    private final DbCredentialCrypto credentialCrypto;
    private final RestTemplate restTemplate;
    private final BoundedTtlCache<String, String> oidcStateCache = new BoundedTtlCache<>(5000, 10 * 60_000L);

    @Autowired(required = false)
    private LicenseService licenseService;

    @Value("${wmdb.enterprise-sso.unlock-dev:false}")
    private boolean unlockForDev;

    private volatile EnterpriseAuthConfig cachedConfig;

    public EnterpriseSsoService(SysUserMapper sysUserMapper,
                                JwtUtils jwtUtils,
                                SysRoleService sysRoleService,
                                ObjectMapper objectMapper,
                                OutboundUrlValidator outboundUrlValidator,
                                DbCredentialCrypto credentialCrypto) {
        this.sysUserMapper = sysUserMapper;
        this.jwtUtils = jwtUtils;
        this.sysRoleService = sysRoleService;
        this.objectMapper = objectMapper;
        this.outboundUrlValidator = outboundUrlValidator;
        this.credentialCrypto = credentialCrypto;
        this.restTemplate = new RestTemplate(OutboundUrlValidator.createNoRedirectRequestFactory(5000, 15000));
    }

    private EnterpriseAuthConfig ensureLoaded() {
        if (cachedConfig == null) {
            synchronized (this) {
                if (cachedConfig == null) {
                    cachedConfig = loadConfigFromDisk();
                }
            }
        }
        return cachedConfig;
    }

    public EnterpriseAuthConfig getConfig(boolean maskSecrets) {
        EnterpriseAuthConfig raw = ensureLoaded();
        if (!maskSecrets) return raw;
        try {
            EnterpriseAuthConfig copy = objectMapper.readValue(objectMapper.writeValueAsString(raw), EnterpriseAuthConfig.class);
            if (copy.getLdap() != null && copy.getLdap().getBindPassword() != null && !copy.getLdap().getBindPassword().isBlank()) {
                copy.getLdap().setBindPassword(MASK_PLACEHOLDER);
            }
            if (copy.getOidc() != null && copy.getOidc().getClientSecret() != null && !copy.getOidc().getClientSecret().isBlank()) {
                copy.getOidc().setClientSecret(MASK_PLACEHOLDER);
            }
            return copy;
        } catch (Exception e) {
            return defaultConfig();
        }
    }

    public synchronized void updateConfig(EnterpriseAuthConfig incoming) {
        if (incoming == null) throw new BusinessException("A0400", "配置不能为空");
        EnterpriseAuthConfig existing = ensureLoaded();
        if (incoming.getLdap() != null && MASK_PLACEHOLDER.equals(incoming.getLdap().getBindPassword())
                && existing.getLdap() != null) {
            incoming.getLdap().setBindPassword(existing.getLdap().getBindPassword());
        }
        if (incoming.getOidc() != null && MASK_PLACEHOLDER.equals(incoming.getOidc().getClientSecret())
                && existing.getOidc() != null) {
            incoming.getOidc().setClientSecret(existing.getOidc().getClientSecret());
        }
        this.cachedConfig = incoming;
        saveConfigToDisk(incoming);
    }

    public Map<String, Object> getPublicProviders() {
        EnterpriseAuthConfig cfg = ensureLoaded();
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ldapEnabled = cfg.getLdap() != null && Boolean.TRUE.equals(cfg.getLdap().getEnabled())
                && cfg.getLdap().getUrl() != null && !cfg.getLdap().getUrl().isBlank();
        boolean oidcEnabled = cfg.getOidc() != null && Boolean.TRUE.equals(cfg.getOidc().getEnabled())
                && cfg.getOidc().getClientId() != null && !cfg.getOidc().getClientId().isBlank();
        out.put("ldapEnabled", ldapEnabled);
        out.put("oidcEnabled", oidcEnabled);
        out.put("oidcProvider", oidcEnabled ? cfg.getOidc().getProvider() : null);
        out.put("oidcDisplayName", oidcEnabled ? resolveOidcLabel(cfg.getOidc()) : null);
        return out;
    }

    /**
     * LDAP / Active Directory 目录认证登录
     */
    public Map<String, Object> authenticateLdap(String username, String password) {
        requireEnterpriseSsoLicense();
        EnterpriseAuthConfig cfg = ensureLoaded();
        LdapConfig ldap = cfg.getLdap();
        if (ldap == null || !Boolean.TRUE.equals(ldap.getEnabled()) || ldap.getUrl() == null || ldap.getUrl().isBlank()) {
            throw new BusinessException("A0400", "管理员尚未启用 LDAP/AD 企业目录认证");
        }
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new BusinessException("A0400", "请输入 LDAP/AD 账号和密码");
        }
        String cleanUser = username.trim();
        String escapedFilterUser = escapeLdapFilterValue(cleanUser);
        String userDn = null;
        String displayName = cleanUser;
        String email = null;

        try {
            if (ldap.getUserDnPattern() != null && !ldap.getUserDnPattern().isBlank()) {
                userDn = ldap.getUserDnPattern().replace("{0}", escapeLdapDnValue(cleanUser));
            } else {
                // 使用管理绑定账号查询用户 DN
                Hashtable<String, String> bindEnv = baseLdapEnv(ldap.getUrl(), ldap.getBindDn(), ldap.getBindPassword());
                DirContext searchCtx = new InitialDirContext(bindEnv);
                try {
                    String filterTpl = (ldap.getUserSearchFilter() != null && !ldap.getUserSearchFilter().isBlank())
                            ? ldap.getUserSearchFilter() : "(|(uid={0})(sAMAccountName={0})(mail={0}))";
                    String filter = filterTpl.replace("{0}", escapedFilterUser);
                    SearchControls sc = new SearchControls();
                    sc.setSearchScope(SearchControls.SUBTREE_SCOPE);
                    sc.setCountLimit(2);
                    NamingEnumeration<SearchResult> results = searchCtx.search(
                            ldap.getBaseDn() != null ? ldap.getBaseDn() : "", filter, sc);
                    if (results.hasMore()) {
                        SearchResult sr = results.next();
                        userDn = sr.getNameInNamespace();
                        Attributes attrs = sr.getAttributes();
                        if (attrs != null) {
                            if (attrs.get("cn") != null) displayName = String.valueOf(attrs.get("cn").get());
                            else if (attrs.get("displayName") != null) displayName = String.valueOf(attrs.get("displayName").get());
                            if (attrs.get("mail") != null) email = String.valueOf(attrs.get("mail").get());
                        }
                    }
                } finally {
                    searchCtx.close();
                }
            }
            if (userDn == null || userDn.isBlank()) {
                throw new BusinessException("A0200", "LDAP 目录中未找到该用户账号");
            }
            // 用用户自身 DN + 密码执行真实绑定校验
            DirContext userCtx = new InitialDirContext(baseLdapEnv(ldap.getUrl(), userDn, password));
            userCtx.close();
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("LDAP auth failed for user {}: {}", cleanUser, e.getMessage());
            throw new BusinessException("A0200", "LDAP/AD 认证失败，请核对域账号与密码");
        }

        SysUser user = upsertExternalUser(cleanUser, displayName, email, "LDAP", userDn,
                ldap.getDefaultRole() != null ? ldap.getDefaultRole() : "DEV");
        return buildLoginResponse(user);
    }

    /**
     * 构造 OIDC / 钉钉 / 企业微信 / 飞书 授权登录地址
     */
    public Map<String, Object> buildOidcAuthorizeUrl() {
        requireEnterpriseSsoLicense();
        EnterpriseAuthConfig cfg = ensureLoaded();
        OidcConfig oidc = cfg.getOidc();
        if (oidc == null || !Boolean.TRUE.equals(oidc.getEnabled())
                || oidc.getAuthorizeEndpoint() == null || oidc.getAuthorizeEndpoint().isBlank()
                || oidc.getClientId() == null || oidc.getClientId().isBlank()) {
            throw new BusinessException("A0400", "管理员尚未完整配置 OIDC 单点登录参数");
        }
        String state = UUID.randomUUID().toString().replace("-", "");
        oidcStateCache.put(state, oidc.getProvider() != null ? oidc.getProvider() : "OIDC", 10 * 60_000L);

        String scope = (oidc.getScope() != null && !oidc.getScope().isBlank()) ? oidc.getScope() : "openid profile email";
        String redirectUri = oidc.getRedirectUri() != null ? oidc.getRedirectUri().trim() : "";
        String sep = oidc.getAuthorizeEndpoint().contains("?") ? "&" : "?";
        String url = oidc.getAuthorizeEndpoint().trim()
                + sep + "response_type=code"
                + "&client_id=" + urlEnc(oidc.getClientId().trim())
                + "&redirect_uri=" + urlEnc(redirectUri)
                + "&scope=" + urlEnc(scope)
                + "&state=" + urlEnc(state);
        return Map.of("authorizeUrl", url, "state", state, "provider", oidc.getProvider() != null ? oidc.getProvider() : "OIDC");
    }

    /**
     * 处理 OIDC 回调授权码换取 Token 与用户信息并签发 Pacer JWT
     */
    public Map<String, Object> handleOidcCallback(String code, String state) {
        requireEnterpriseSsoLicense();
        if (code == null || code.isBlank() || state == null || state.isBlank()) {
            throw new BusinessException("A0400", "OIDC 回调缺少 code 或 state 参数");
        }
        String cachedProvider = oidcStateCache.get(state.trim());
        if (cachedProvider == null) {
            throw new BusinessException("A0400", "OIDC 登录 state 已过期或无效，请重新发起单点登录");
        }
        oidcStateCache.remove(state.trim());

        EnterpriseAuthConfig cfg = ensureLoaded();
        OidcConfig oidc = cfg.getOidc();
        if (oidc == null || !Boolean.TRUE.equals(oidc.getEnabled())) {
            throw new BusinessException("A0400", "OIDC 单点登录未启用");
        }
        outboundUrlValidator.validateOrThrow(oidc.getTokenEndpoint());
        outboundUrlValidator.validateOrThrow(oidc.getUserinfoEndpoint());

        try {
            HttpHeaders tokenHeaders = new HttpHeaders();
            tokenHeaders.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("grant_type", "authorization_code");
            form.add("code", code.trim());
            form.add("client_id", oidc.getClientId().trim());
            form.add("client_secret", oidc.getClientSecret() != null ? oidc.getClientSecret().trim() : "");
            if (oidc.getRedirectUri() != null && !oidc.getRedirectUri().isBlank()) {
                form.add("redirect_uri", oidc.getRedirectUri().trim());
            }
            ResponseEntity<String> tokenResp = restTemplate.postForEntity(
                    oidc.getTokenEndpoint().trim(), new HttpEntity<>(form, tokenHeaders), String.class);
            if (!tokenResp.getStatusCode().is2xxSuccessful() || tokenResp.getBody() == null) {
                throw new BusinessException("A0200", "OIDC 令牌换取失败 (HTTP " + tokenResp.getStatusCode().value() + ")");
            }
            JsonNode tokenJson = objectMapper.readTree(tokenResp.getBody());
            String accessToken = tokenJson.path("access_token").asText("");
            if (accessToken.isBlank()) {
                throw new BusinessException("A0200", "OIDC 提供商未返回有效 access_token");
            }

            HttpHeaders uiHeaders = new HttpHeaders();
            uiHeaders.setBearerAuth(accessToken);
            ResponseEntity<String> uiResp = restTemplate.exchange(
                    oidc.getUserinfoEndpoint().trim(), HttpMethod.GET, new HttpEntity<>(uiHeaders), String.class);
            if (!uiResp.getStatusCode().is2xxSuccessful() || uiResp.getBody() == null) {
                throw new BusinessException("A0200", "OIDC 用户信息接口调用失败");
            }
            JsonNode ui = objectMapper.readTree(uiResp.getBody());
            String sub = firstNonBlank(ui, "sub", "unionid", "open_id", "userid", "id");
            String username = firstNonBlank(ui, "preferred_username", "username", "email", "sub");
            String name = firstNonBlank(ui, "name", "nickname", "nick", "preferred_username");
            String email = firstNonBlank(ui, "email");
            if (username.isBlank()) {
                username = "oidc_" + (sub.isBlank() ? UUID.randomUUID().toString().substring(0, 8) : sub);
            }
            String safeUsername = username.contains("@") ? username.substring(0, username.indexOf('@')) : username;
            safeUsername = safeUsername.replaceAll("[^a-zA-Z0-9_.-]", "_");

            SysUser user = upsertExternalUser(safeUsername, name.isBlank() ? safeUsername : name,
                    email.isBlank() ? null : email, "OIDC", sub.isBlank() ? username : sub,
                    oidc.getDefaultRole() != null ? oidc.getDefaultRole() : "DEV");
            return buildLoginResponse(user);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.error("OIDC callback failed: {}", e.getMessage());
            throw new BusinessException("A0200", "OIDC 单点登录失败：" + e.getMessage());
        }
    }

    public static String escapeLdapFilterValue(String input) {
        if (input == null) return "";
        StringBuilder sb = new StringBuilder(input.length());
        for (char c : input.toCharArray()) {
            switch (c) {
                case '\\' -> sb.append("\\5c");
                case '*' -> sb.append("\\2a");
                case '(' -> sb.append("\\28");
                case ')' -> sb.append("\\29");
                case '\0' -> sb.append("\\00");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String escapeLdapDnValue(String input) {
        if (input == null) return "";
        StringBuilder sb = new StringBuilder(input.length());
        for (char c : input.toCharArray()) {
            if (",+\"\\<>;=".indexOf(c) >= 0) sb.append('\\');
            sb.append(c);
        }
        return sb.toString();
    }

    private SysUser upsertExternalUser(String username, String realName, String email,
                                       String authSource, String externalId, String defaultRole) {
        SysUser user = null;
        if (externalId != null && !externalId.isBlank()) {
            user = sysUserMapper.selectOne(new QueryWrapper<SysUser>()
                    .eq("auth_source", authSource).eq("external_id", externalId).last("LIMIT 1"));
        }
        if (user == null) {
            SysUser byUsername = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("username", username).last("LIMIT 1"));
            if (byUsername != null) {
                String existingSource = byUsername.getAuthSource();
                boolean sameSource = existingSource != null && existingSource.equalsIgnoreCase(authSource);
                boolean isLocal = existingSource == null || existingSource.isBlank() || "LOCAL".equalsIgnoreCase(existingSource);
                String upperRole = byUsername.getRole() != null ? byUsername.getRole().toUpperCase(Locale.ROOT) : "";
                boolean privileged = upperRole.contains("ADMIN") || upperRole.contains("DBA");
                if (!sameSource && (privileged || !isLocal)) {
                    throw new BusinessException("A0403",
                            "外部身份标识 [" + username + "] 与本地受保护账号冲突，请联系系统管理员手动绑定");
                }
                user = byUsername;
            }
        }
        if (user == null) {
            user = SysUser.builder()
                    .tenantId("1")
                    .username(username)
                    .realName(realName != null && !realName.isBlank() ? realName : username)
                    .email(email)
                    .role(defaultRole != null && !defaultRole.isBlank() ? defaultRole.toUpperCase(Locale.ROOT) : "DEV")
                    .resourceGroup("[\"默认核心业务资源组\"]")
                    .status(1)
                    .authSource(authSource)
                    .externalId(externalId)
                    .emailVerified(email != null ? 1 : 0)
                    .phoneVerified(0)
                    .build();
            sysUserMapper.insert(user);
        } else {
            if (user.getStatus() != null && user.getStatus() == 0) {
                throw new BusinessException("A0301", "账号已被管理员禁用，请联系运维处理");
            }
            boolean changed = false;
            if (realName != null && !realName.isBlank() && !realName.equals(user.getRealName())) {
                user.setRealName(realName);
                changed = true;
            }
            if (user.getAuthSource() == null || user.getAuthSource().isBlank()) {
                user.setAuthSource(authSource);
                changed = true;
            }
            if (changed) sysUserMapper.updateById(user);
        }
        return user;
    }

    private Map<String, Object> buildLoginResponse(SysUser user) {
        String role = user.getRole() != null && !user.getRole().isBlank() ? user.getRole() : "DEV";
        String realName = user.getRealName() != null && !user.getRealName().isBlank()
                ? user.getRealName().trim() : user.getUsername();
        String token = jwtUtils.generateToken(user.getUsername(), realName);
        String refreshToken = jwtUtils.generateRefreshToken(user.getUsername(), realName);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", token);
        out.put("refreshToken", refreshToken);
        out.put("expiresIn", Math.max(60L, jwtUtils.getExpirationTime() / 1000L));
        out.put("userId", user.getId());
        out.put("username", user.getUsername());
        out.put("realName", realName);
        out.put("role", role);
        out.put("authSource", user.getAuthSource());
        out.put("permissions", sysRoleService.getPermissionsByRole(role.split("[,\\[\\]\\s\"]+")[0]));
        return out;
    }

    private void requireEnterpriseSsoLicense() {
        if (unlockForDev || licenseService == null) return;
        if (!licenseService.isFeatureEnabled(LicenseFeature.ENTERPRISE_SSO)) {
            throw new BusinessException("A0403", "LDAP/AD 与 OIDC 企业单点登录属于企业版功能，请在【授权管理】中导入企业版授权");
        }
    }

    private static Hashtable<String, String> baseLdapEnv(String url, String principal, String credentials) {
        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, url.trim());
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        if (principal != null) env.put(Context.SECURITY_PRINCIPAL, principal);
        if (credentials != null) env.put(Context.SECURITY_CREDENTIALS, credentials);
        env.put("com.sun.jndi.ldap.connect.timeout", "5000");
        env.put("com.sun.jndi.ldap.read.timeout", "5000");
        return env;
    }

    private static String firstNonBlank(JsonNode node, String... fields) {
        if (node == null) return "";
        for (String f : fields) {
            String v = node.path(f).asText("").trim();
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    private static String resolveOidcLabel(OidcConfig oidc) {
        if (oidc.getDisplayName() != null && !oidc.getDisplayName().isBlank()) return oidc.getDisplayName().trim();
        String p = oidc.getProvider() != null ? oidc.getProvider().toUpperCase(Locale.ROOT) : "OIDC";
        return switch (p) {
            case "DINGTALK" -> "钉钉扫码/单点登录";
            case "WECOM" -> "企业微信单点登录";
            case "FEISHU" -> "飞书单点登录";
            default -> "企业 OIDC 单点登录";
        };
    }

    private static String urlEnc(String s) {
        return URLEncoder.encode(s != null ? s : "", StandardCharsets.UTF_8);
    }

    private EnterpriseAuthConfig loadConfigFromDisk() {
        try {
            File f = new File(CONFIG_FILE);
            if (f.exists()) {
                EnterpriseAuthConfig cfg = objectMapper.readValue(f, EnterpriseAuthConfig.class);
                if (cfg.getLdap() != null && cfg.getLdap().getBindPassword() != null && !cfg.getLdap().getBindPassword().isBlank()) {
                    cfg.getLdap().setBindPassword(credentialCrypto.decrypt(cfg.getLdap().getBindPassword()));
                }
                if (cfg.getOidc() != null && cfg.getOidc().getClientSecret() != null && !cfg.getOidc().getClientSecret().isBlank()) {
                    cfg.getOidc().setClientSecret(credentialCrypto.decrypt(cfg.getOidc().getClientSecret()));
                }
                return cfg;
            }
        } catch (Exception e) {
            log.warn("Load enterprise_auth_config.json failed: {}", e.getMessage());
        }
        return defaultConfig();
    }

    private void saveConfigToDisk(EnterpriseAuthConfig cfg) {
        try {
            EnterpriseAuthConfig toSave = objectMapper.readValue(objectMapper.writeValueAsString(cfg), EnterpriseAuthConfig.class);
            if (toSave.getLdap() != null && toSave.getLdap().getBindPassword() != null && !toSave.getLdap().getBindPassword().isBlank()) {
                toSave.getLdap().setBindPassword(credentialCrypto.encrypt(toSave.getLdap().getBindPassword()));
            }
            if (toSave.getOidc() != null && toSave.getOidc().getClientSecret() != null && !toSave.getOidc().getClientSecret().isBlank()) {
                toSave.getOidc().setClientSecret(credentialCrypto.encrypt(toSave.getOidc().getClientSecret()));
            }
            File f = new File(CONFIG_FILE);
            if (f.getParentFile() != null && !f.getParentFile().exists()) f.getParentFile().mkdirs();
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(f, toSave);
        } catch (Exception e) {
            log.error("Save enterprise_auth_config.json failed: {}", e.getMessage());
        }
    }

    private static EnterpriseAuthConfig defaultConfig() {
        return EnterpriseAuthConfig.builder()
                .ldap(LdapConfig.builder()
                        .enabled(false)
                        .url("ldap://ldap.example.com:389")
                        .baseDn("dc=example,dc=com")
                        .userSearchFilter("(|(uid={0})(sAMAccountName={0})(mail={0}))")
                        .defaultRole("DEV")
                        .build())
                .oidc(OidcConfig.builder()
                        .enabled(false)
                        .provider("GENERIC")
                        .displayName("企业 OIDC 单点登录")
                        .scope("openid profile email")
                        .defaultRole("DEV")
                        .build())
                .build();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EnterpriseAuthConfig {
        private LdapConfig ldap;
        private OidcConfig oidc;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LdapConfig {
        private Boolean enabled;
        private String url;
        private String baseDn;
        private String bindDn;
        private String bindPassword;
        private String userDnPattern;
        private String userSearchFilter;
        private String defaultRole;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OidcConfig {
        private Boolean enabled;
        private String provider; // GENERIC / DINGTALK / WECOM / FEISHU
        private String displayName;
        private String clientId;
        private String clientSecret;
        private String authorizeEndpoint;
        private String tokenEndpoint;
        private String userinfoEndpoint;
        private String redirectUri;
        private String scope;
        private String defaultRole;
    }
}
