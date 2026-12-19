package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.common.annotation.RateLimit;
import com.wmdb.security.SmUtils;
import com.wmdb.service.AuthService;
import com.wmdb.service.BrandingService;
import com.wmdb.service.EmailService;
import com.wmdb.service.SmsDeliveryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.util.HashMap;
import java.util.Map;

/**
 * 认证控制器
 */
@Tag(name = "用户认证与授权", description = "提供账号密码登录、手机/邮箱验证码登录、公开安全配置及会话注销")
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;
    private final JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private BrandingService brandingService;

    @Autowired(required = false)
    private SmsDeliveryService smsDeliveryService;

    @Autowired(required = false)
    private EmailService emailService;

    @Value("${wmdb.security.trust-proxy-headers:false}")
    private boolean trustProxyHeaders = false;

    public AuthController(AuthService authService, JdbcTemplate jdbcTemplate) {
        this.authService = authService;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Operation(summary = "发送手机短信验证码", description = "输入11位手机号获取短信验证码（需管理员已配置云短信服务）")
    @RateLimit(time = 60, count = 10)
    @PostMapping("/send-code")
    public Result<Map<String, String>> sendCode(@RequestBody SendCodeRequest sendCodeRequest, HttpServletRequest request) {
        String code = authService.sendSmsCode(sendCodeRequest.getPhone(), request);
        Map<String, String> response = new HashMap<>();
        response.put("phone", sendCodeRequest.getPhone());
        if (authService.isDevShortcutAllowed(request) && (smsDeliveryService == null || !smsDeliveryService.isSmsConfigured())) {
            response.put("code", code); // 仅本机开发环境未配置真实短信网关时返回测试码
        }
        response.put("message", "验证码发送成功");
        return Result.success(response);
    }

    /**
     * 发送企业邮箱动态安全验证码
     *
     * @param req 邮箱请求封装
     * @return 响应结果
     */
    @Operation(summary = "发送企业邮箱安全验证码", description = "向指定邮箱发送6位动态安全验证码")
    @RateLimit(time = 60, count = 10)
    @PostMapping("/send-email-code")
    public Result<Map<String, String>> sendEmailCode(@RequestBody SendEmailCodeRequest req) {
        authService.sendEmailCode(req.getEmail());
        Map<String, String> response = new HashMap<>();
        response.put("email", req.getEmail());
        response.put("message", "安全验证码已发送至您的邮箱，请注意查收并在5分钟内完成核查");
        return Result.success(response);
    }

    /**
     * 用户统一登录接口（支持 账号密码登录 与 手机验证码登录）
     *
     * @param loginRequest 登录请求参数封装
     * @return 包含 Token 的响应实体
     */
    @Operation(summary = "用户登录认证", description = "支持账号密码登录（用户名/身份证号/手机号/企业邮箱）与手机验证码快速登录")
    @RateLimit(time = 60, count = 10)
    @PostMapping("/login")
    public Result<Map<String, Object>> login(@RequestBody LoginRequest loginRequest, HttpServletRequest request) {
        Map<String, Object> response;
        String loggedUsername;

        // 判断登录类型：手机验证码登录
        if ("PHONE_CODE".equalsIgnoreCase(loginRequest.getLoginType()) ||
                (loginRequest.getPhone() != null && !loginRequest.getPhone().isEmpty() && loginRequest.getCode() != null && !loginRequest.getCode().isEmpty())) {
            response = authService.loginByPhoneFull(loginRequest.getPhone(), loginRequest.getCode(), loginRequest.getTotpCode(), request);
            loggedUsername = response.get("username") != null ? String.valueOf(response.get("username")) : loginRequest.getPhone();
        } else {
            // 账号密码登录（兼容 account, idCard, username, email, phone 传参）
            String account = loginRequest.getAccount();
            if (account == null || account.isEmpty()) {
                account = loginRequest.getEmail();
            }
            if (account == null || account.isEmpty()) {
                account = loginRequest.getIdCard();
            }
            if (account == null || account.isEmpty()) {
                account = loginRequest.getUsername();
            }
            if (account == null || account.isEmpty()) {
                account = loginRequest.getPhone();
            }
            response = authService.loginFull(account, loginRequest.getPassword(), loginRequest.getTotpCode());
            loggedUsername = response.get("username") != null ? String.valueOf(response.get("username")) : account;
        }

        // 自动记录全平台跨系统登录审计轨迹，供超级管理员大屏实时检视
        recordAuthAuditTrace(loggedUsername, loginRequest.getSystemName(), "USER_LOGIN", request);

        return Result.success(response);
    }

    /**
     * 多渠道用户自主注册
     */
    @Operation(summary = "用户多渠道注册", description = "需管理员开启自助注册开关后方可使用")
    @RateLimit(time = 60, count = 10)
    @PostMapping("/register")
    public Result<Map<String, String>> register(@RequestBody com.wmdb.model.RegisterRequestDTO registerRequest, HttpServletRequest request) {
        String token = authService.register(registerRequest, request);
        String regUser = registerRequest.getUsername() != null && !registerRequest.getUsername().isEmpty()
                ? registerRequest.getUsername()
                : (registerRequest.getEmail() != null ? registerRequest.getEmail() : registerRequest.getPhone());
        recordAuthAuditTrace(regUser, null, "USER_REGISTER", request);

        Map<String, String> response = new HashMap<>();
        response.put("token", token);
        response.put("message", "注册成功并已自动登录");
        return Result.success(response);
    }

    /**
     * 通过邮箱或手机验证码重置密码
     */
    @Operation(summary = "通过邮箱或手机验证码重置密码", description = "校验邮箱/手机号及验证码后更新账号密码")
    @RateLimit(time = 60, count = 10)
    @PostMapping("/reset-password")
    public Result<Map<String, String>> resetPassword(@RequestBody ResetPasswordRequest req, HttpServletRequest request) {
        if (req == null) {
            throw new com.wmdb.exception.BusinessException("A0400", "请求参数不能为空");
        }
        String accountTarget = req.getEmail();
        if (accountTarget == null || accountTarget.trim().isEmpty()) {
            accountTarget = req.getPhone();
        }
        if (accountTarget == null || accountTarget.trim().isEmpty()) {
            accountTarget = req.getTarget();
        }
        authService.resetPasswordWithEmail(accountTarget, req.getCode(), req.getNewPassword(), request);
        recordAuthAuditTrace(accountTarget, null, "RESET_PASSWORD", request);

        Map<String, String> response = new HashMap<>();
        response.put("message", "密码重置成功，请使用新密码重新登录");
        return Result.success(response);
    }

    /**
     * 记录认证审计轨迹至 sys_audit_log（B22：移除外部关联平台硬编码与未受信任 XFF 伪造）
     */
    private void recordAuthAuditTrace(String username, String explicitSystem, String operation, HttpServletRequest request) {
        if (username == null || username.trim().isEmpty()) return;
        try {
            String productName = brandingService != null ? brandingService.getProductName() : "稳骥 Pacer";
            String sysName = (explicitSystem != null && !explicitSystem.trim().isEmpty())
                    ? explicitSystem.trim() : productName;
            String clientIp = request != null ? request.getRemoteAddr() : "127.0.0.1";
            if (trustProxyHeaders && request != null) {
                String xff = request.getHeader("X-Forwarded-For");
                if (xff != null && !xff.isBlank()) {
                    clientIp = xff.split(",")[0].trim();
                }
            }
            String details = switch (operation) {
                case "USER_REGISTER" -> "新用户在【" + sysName + "】完成账号注册";
                case "RESET_PASSWORD" -> "用户在【" + sysName + "】完成密码重置";
                default -> "用户认证登录【" + sysName + "】";
            };
            jdbcTemplate.update(
                    "INSERT INTO sys_audit_log (tenant_id, username, resource_type, operation, details, ip_address, result, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    1L, username.trim(), sysName, operation, details, clientIp, "SUCCESS", new Timestamp(System.currentTimeMillis())
            );
        } catch (Exception ignored) {}
    }

    @Operation(summary = "获取登录页公开配置（品牌白标、自助注册开关、短信与加密状态）")
    @GetMapping("/public-config")
    public Result<Map<String, Object>> getPublicConfig(HttpServletRequest request) {
        Map<String, Object> resp = new HashMap<>();
        BrandingService.BrandingConfig brand = brandingService != null
                ? brandingService.getBranding()
                : BrandingService.BrandingConfig.builder()
                .productName("稳骥 Pacer")
                .desktopAppName("Pacer Studio")
                .companyName("稳骥 Pacer 企业数据库治理平台")
                .website("")
                .supportEmail("")
                .icpRecord("")
                .allowSelfRegister(authService.isSelfRegisterAllowed())
                .build();
        resp.put("productName", brand.getProductName());
        resp.put("desktopAppName", brand.getDesktopAppName());
        resp.put("companyName", brand.getCompanyName());
        resp.put("website", brand.getWebsite());
        resp.put("supportEmail", brand.getSupportEmail());
        resp.put("icpRecord", brand.getIcpRecord());
        resp.put("allowSelfRegister", authService.isSelfRegisterAllowed());
        resp.put("smsEnabled", authService.isSmsAvailable(request));
        resp.put("smsProvider", smsDeliveryService != null ? smsDeliveryService.getConfiguredProvider() : "NONE");
        resp.put("emailEnabled", emailService != null && emailService.isEmailConfigured());
        boolean sm2Enabled = SmUtils.isSm2Enabled();
        resp.put("sm2Enabled", sm2Enabled);
        resp.put("publicKey", sm2Enabled ? SmUtils.getSm2PublicKey() : "");
        return Result.success(resp);
    }

    @Operation(summary = "认证网关健康检查")
    @GetMapping("/health")
    public Result<Map<String, Object>> health() {
        return Result.success(Map.of("status", "UP", "service", "wmdb-backend"));
    }

    @Operation(summary = "获取登录密码传输加密配置", description = "动态返回当前服务端 SM2 加密开关状态与公钥，未配置生产密钥时返回 sm2Enabled=false")
    @GetMapping("/crypto-config")
    public Result<Map<String, Object>> getCryptoConfig() {
        boolean sm2Enabled = SmUtils.isSm2Enabled();
        String publicKey = sm2Enabled ? SmUtils.getSm2PublicKey() : "";
        Map<String, Object> resp = new HashMap<>();
        resp.put("sm2Enabled", sm2Enabled);
        resp.put("publicKey", publicKey);
        return Result.success(resp);
    }

    /**
     * 刷新访问令牌（使用有效 Refresh Token 轮换签发新的 Access Token + Refresh Token）
     */
    @Operation(summary = "刷新访问令牌", description = "供桌面客户端与 Web 端无感续期登录态，每次刷新自动轮换并吊销旧刷新令牌")
    @RateLimit(time = 60, count = 30)
    @PostMapping("/refresh")
    public Result<Map<String, Object>> refresh(@RequestBody(required = false) Map<String, String> body) {
        String refreshToken = body != null ? body.get("refreshToken") : null;
        return Result.success(authService.refreshSession(refreshToken));
    }

    /**
     * 退出登录，将当前 Token 与可选 Refresh Token 加入黑名单并吊销对应会话
     */
    @Operation(summary = "退出登录", description = "吊销当前登录态令牌及统一认证会话")
    @RateLimit(time = 60, count = 20)
    @PostMapping("/logout")
    public Result<Map<String, Object>> logout(@RequestHeader(value = "Authorization", required = false) String authHeader,
                                              @RequestBody(required = false) Map<String, String> body) {
        String refreshToken = body != null ? body.get("refreshToken") : null;
        authService.logout(authHeader, refreshToken);
        return Result.success(Map.of("message", "已安全退出登录"));
    }

    /**
     * 获取当前登录用户画像、角色与已授权的系统页签功能权限列表
     */
    @Operation(summary = "获取当前登录用户信息及页签权限", description = "解析 JWT Token 并返回用户名、角色、组织及可访问的页签路由清单")
    @GetMapping("/user-info")
    public Result<Map<String, Object>> getUserInfo(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        return Result.success(authService.getCurrentUserInfo(authHeader));
    }

    /**
     * 发送短信验证码请求封装类
     */
    @Data
    public static class SendCodeRequest {
        private String phone;
    }

    /**
     * 发送邮箱验证码请求封装类
     */
    @Data
    public static class SendEmailCodeRequest {
        private String email;
    }

    /**
     * 登录请求参数封装类
     */
    @Data
    public static class LoginRequest {
        /**
         * 登录模式：ACCOUNT_PASSWORD (默认) 或 PHONE_CODE
         */
        private String loginType;

        /**
         * 统一登录账号（用户名、身份证、手机号或企业邮箱）
         */
        private String account;

        /**
         * 企业邮箱（兼容传参）
         */
        private String email;

        /**
         * 身份证号码（兼容旧接口）
         */
        private String idCard;

        /**
         * 用户名（兼容传参）
         */
        private String username;

        /**
         * 手机号
         */
        private String phone;

        /**
         * 密码（SM2 加密或明文）
         */
        private String password;

        /**
         * 短信或邮箱验证码
         */
        private String code;

        /**
         * F4: 2FA 双因素认证动态码或恢复码
         */
        private String totpCode;

        /**
         * 可选：来源业务系统名称
         */
        private String systemName;
    }

    /**
     * 重置密码请求封装类
     */
    @Data
    public static class ResetPasswordRequest {
        private String email;
        private String phone;
        private String target;
        private String code;
        private String newPassword;
    }
}
