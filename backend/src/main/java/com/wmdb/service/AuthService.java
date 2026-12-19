package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.license.LicenseService;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.RegisterRequestDTO;
import com.wmdb.model.SysUser;
import com.wmdb.security.DevProfileSafetyGuard;
import com.wmdb.security.JwtBlacklistService;
import com.wmdb.security.JwtTokenResolver;
import com.wmdb.security.JwtTokenResolver.ResolvedPrincipal;
import com.wmdb.security.JwtUtils;
import com.wmdb.security.SmUtils;
import com.wmdb.security.VerificationCodeStore;
import com.wmdb.utils.BoundedTtlCache;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 认证授权服务
 * <p>
 * 1. 所有登录/注册/SSO 路径统一签发以不可变规范 username 为 Subject 的 JWT；
 * 2. 注册严格校验 username / phone / idCard / email 格式与跨列防重，生产默认禁用免验证注册；
 * 3. 新密码统一采用 BCrypt 加盐慢哈希存储，兼容历史 SM3 并在登录成功后透明升级为 BCrypt；
 * 4. 内置按账号维度的登录失败锁定防爆破，退出登录先验签后入有界黑名单。
 * </p>
 */
@Service
@Slf4j
public class AuthService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_.-]{2,31}$");
    private static final Pattern PHONE_PATTERN = Pattern.compile("^1[3-9]\\d{9}$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Pattern ID_CARD_PATTERN = Pattern.compile("^[1-9]\\d{5}(19|20)\\d{2}(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx]$");
    private static final Set<String> RESERVED_USERNAMES = Set.of("admin", "root", "system", "system_admin", "administrator", "superadmin");

    private static final int MAX_LOGIN_FAILURES = 5;
    private static final long LOCKOUT_WINDOW_MILLIS = TimeUnit.MINUTES.toMillis(15);

    private final BoundedTtlCache<String, Integer> accountFailureCache =
            new BoundedTtlCache<>(50_000, LOCKOUT_WINDOW_MILLIS);

    @Value("${spring.profiles.active:prod}")
    private String activeProfile;

    @Value("${wmdb.auth.allow-unverified-register:false}")
    private boolean allowUnverifiedRegister;

    @Value("${wmdb.auth.allow-self-register:false}")
    private boolean allowSelfRegisterProperty;

    @Autowired(required = false)
    private SmsDeliveryService smsDeliveryService;

    @Autowired(required = false)
    private BrandingService brandingService;

    @Autowired(required = false)
    private DevProfileSafetyGuard devProfileSafetyGuard;

    @Autowired(required = false)
    private TotpService totpService;

    public boolean isDevEnvironment() {
        if (activeProfile == null) return false;
        return Arrays.stream(activeProfile.split(","))
                .map(String::trim)
                .anyMatch(p -> "dev".equalsIgnoreCase(p) || "local".equalsIgnoreCase(p));
    }

    public boolean isDevShortcutAllowed(HttpServletRequest request) {
        if (devProfileSafetyGuard != null) {
            return devProfileSafetyGuard.isDevShortcutAllowed(request);
        }
        return isDevEnvironment() && DevProfileSafetyGuard.isLoopbackRequest(request);
    }

    public boolean isSelfRegisterAllowed() {
        if (brandingService != null) {
            return brandingService.isAllowSelfRegister();
        }
        return allowSelfRegisterProperty;
    }

    public boolean isSmsAvailable(HttpServletRequest request) {
        if (smsDeliveryService != null && smsDeliveryService.isSmsConfigured()) {
            return true;
        }
        return isDevShortcutAllowed(request);
    }

    private final JwtUtils jwtUtils;
    private final SysUserMapper sysUserMapper;
    private final RedisTemplate<String, Object> redisTemplate;
    private final UserDisplayNameService userDisplayNameService;
    private final SysRoleService sysRoleService;
    private final EmailService emailService;
    private final JwtTokenResolver jwtTokenResolver;
    private final JwtBlacklistService jwtBlacklistService;
    private final UserService userService;
    private final VerificationCodeStore verificationCodeStore;
    private final PasswordEncoder passwordEncoder;
    private final LicenseService licenseService;

    public AuthService(JwtUtils jwtUtils,
                       SysUserMapper sysUserMapper,
                       @Autowired(required = false) RedisTemplate<String, Object> redisTemplate,
                       UserDisplayNameService userDisplayNameService,
                       SysRoleService sysRoleService,
                       @Autowired(required = false) EmailService emailService,
                       JwtTokenResolver jwtTokenResolver,
                       JwtBlacklistService jwtBlacklistService,
                       UserService userService,
                       VerificationCodeStore verificationCodeStore,
                       PasswordEncoder passwordEncoder,
                       LicenseService licenseService) {
        this.jwtUtils = jwtUtils;
        this.sysUserMapper = sysUserMapper;
        this.redisTemplate = redisTemplate;
        this.userDisplayNameService = userDisplayNameService;
        this.sysRoleService = sysRoleService;
        this.emailService = emailService;
        this.jwtTokenResolver = jwtTokenResolver;
        this.jwtBlacklistService = jwtBlacklistService;
        this.userService = userService;
        this.verificationCodeStore = verificationCodeStore;
        this.passwordEncoder = passwordEncoder;
        this.licenseService = licenseService;
    }

    /**
     * 发送企业邮箱动态验证码
     */
    public String sendEmailCode(String email) {
        if (email == null || !EMAIL_PATTERN.matcher(email.trim()).matches()) {
            throw new BusinessException("A0400", "邮箱格式不正确，请输入有效的企业电子邮箱");
        }
        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        String code = String.format("%06d", SECURE_RANDOM.nextInt(1_000_000));
        verificationCodeStore.storeEmailCode(normalizedEmail, code);

        if (emailService != null) {
            emailService.sendVerificationCode(normalizedEmail, code);
        } else if (isDevEnvironment()) {
            log.info("[DEV Email OTP] to={}, code={} (TTL 5m)", normalizedEmail, code);
        } else {
            log.warn("EmailService not configured; verification email not dispatched");
        }
        return code;
    }

    /**
     * 发送手机短信验证码（B10 / B18：生产环境走真实云短信网关，未配置时明确报错；dev 固定 123456 仅限本机回环请求）
     */
    public String sendSmsCode(String phone) {
        return sendSmsCode(phone, null);
    }

    public String sendSmsCode(String phone, HttpServletRequest request) {
        if (phone == null || !PHONE_PATTERN.matcher(phone.trim()).matches()) {
            throw new BusinessException("A0400", "请输入正确的 11 位手机号码");
        }
        String normalizedPhone = phone.trim();
        boolean devLocalMock = isDevShortcutAllowed(request);
        boolean smsConfigured = smsDeliveryService != null && smsDeliveryService.isSmsConfigured();

        if (!smsConfigured && !devLocalMock) {
            throw new BusinessException("A0400", "系统未配置短信服务商，暂不支持手机验证码登录，请使用账号密码登录或联系管理员配置阿里云/腾讯云短信");
        }

        String code = (devLocalMock && !smsConfigured)
                ? "123456"
                : String.format("%06d", SECURE_RANDOM.nextInt(1_000_000));
        verificationCodeStore.storeSmsCode(normalizedPhone, code);

        if (smsConfigured) {
            SmsDeliveryService.SmsSendResult sendResult = smsDeliveryService.sendOtp(normalizedPhone, code);
            if (!sendResult.success()) {
                verificationCodeStore.invalidateSmsCode(normalizedPhone);
                throw new BusinessException("A0500", "短信验证码发送失败：" + sendResult.message());
            }
            log.info("[SMS OTP] 已通过云短信通道发送 5 分钟动态验证码");
        } else {
            log.info("[DEV LOCAL SMS OTP] phone={}, code={} (TTL 5m, loopback only)", normalizedPhone, code);
        }
        return code;
    }

    /**
     * 手机验证码快速登录（B10 / B15 / B18）
     */
    public String loginByPhone(String phone, String code) {
        return loginByPhone(phone, code, null);
    }

    public String loginByPhone(String phone, String code, HttpServletRequest request) {
        Map<String, Object> full = loginByPhoneFull(phone, code, null, request);
        if (Boolean.TRUE.equals(full.get("requires2fa"))) {
            throw new BusinessException("A0400", String.valueOf(full.getOrDefault("message", "该账号已开启双因素认证 (2FA)")));
        }
        return String.valueOf(full.get("token"));
    }

    public Map<String, Object> loginByPhoneFull(String phone, String code, String totpCode, HttpServletRequest request) {
        if (phone == null || !PHONE_PATTERN.matcher(phone.trim()).matches()) {
            throw new BusinessException("A0400", "手机号码格式不正确");
        }
        if (code == null || code.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入验证码");
        }
        boolean devLocalMock = isDevShortcutAllowed(request);
        boolean smsConfigured = smsDeliveryService != null && smsDeliveryService.isSmsConfigured();
        if (!smsConfigured && !devLocalMock) {
            throw new BusinessException("A0400", "系统未配置短信服务商，暂不支持手机验证码登录");
        }

        String normalizedPhone = phone.trim();
        String trimmedCode = code.trim();
        String lockoutKey = "phone:" + normalizedPhone;
        checkAccountNotLocked(lockoutKey);

        boolean codeValid = verificationCodeStore.verifyAndConsumeSmsCode(normalizedPhone, trimmedCode, devLocalMock);
        if (!codeValid) {
            int failures = recordLoginFailure(lockoutKey);
            if (failures >= MAX_LOGIN_FAILURES) {
                verificationCodeStore.invalidateSmsCode(normalizedPhone);
            }
            throw new BusinessException("A0400", "验证码错误或已过期");
        }
        clearLoginFailures(lockoutKey);

        SysUser user = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("phone", normalizedPhone).last("LIMIT 1"));
        if (user == null) {
            if (!isSelfRegisterAllowed()) {
                throw new BusinessException("A0403", "该手机号未绑定平台账号，且系统已关闭自助注册，请联系管理员添加账号");
            }
            licenseService.checkUserQuota();
            String generatedUsername = "u_" + normalizedPhone;
            String randomBcrypt = passwordEncoder.encode(UUID.randomUUID().toString());
            user = new SysUser();
            user.setTenantId("1");
            user.setPhone(normalizedPhone);
            user.setUsername(generatedUsername);
            user.setRealName("手机用户" + normalizedPhone.substring(7));
            user.setRole("DEV");
            user.setPasswordHash(randomBcrypt);
            user.setPasswordCipher(randomBcrypt);
            user.setStatus(1);
            user.setPhoneVerified(1);
            user.setEmailVerified(0);
            try {
                sysUserMapper.insert(user);
            } catch (Exception e) {
                log.warn("Insert phone user conflict, re-querying: {}", e.getMessage());
                user = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("phone", normalizedPhone).last("LIMIT 1"));
            }
        } else {
            if (user.getStatus() != null && user.getStatus() == 0) {
                throw new BusinessException("A0301", "该账号已被管理员冻结禁用，请联系系统管理员");
            }
            if (user.getPhoneVerified() == null || user.getPhoneVerified() == 0) {
                user.setPhoneVerified(1);
                sysUserMapper.updateById(user);
            }
        }

        if (user == null || user.getUsername() == null || user.getUsername().trim().isEmpty()) {
            throw new BusinessException("B0500", "用户账号初始化失败，请重试");
        }

        // 统一强制校验 2FA，防止短信登录绕过双因素认证
        if (totpService != null && totpService.isTotpEnabled(user)) {
            if (totpCode == null || totpCode.trim().isEmpty()) {
                Map<String, Object> challenge = new HashMap<>();
                challenge.put("requires2fa", true);
                challenge.put("username", user.getUsername());
                challenge.put("message", "该账号已开启双因素认证 (2FA)，请输入验证器 6 位动态码或应急恢复码");
                return challenge;
            }
            if (!totpService.verifyUserCode(user, totpCode)) {
                recordLoginFailure("uid:" + user.getId());
                throw new BusinessException("A0400", "双因素动态验证码错误或已过期");
            }
        }

        return issueSessionResponse(user);
    }

    public static boolean isLikelySm2Cipher(String value) {
        return SmUtils.isLikelySm2Cipher(value);
    }

    public static String resolvePlainPassword(String encryptedPassword) {
        return SmUtils.decryptPasswordFailClosed(encryptedPassword);
    }

    private static boolean isBcryptHash(String value) {
        return value != null && (value.startsWith("$2a$") || value.startsWith("$2b$") || value.startsWith("$2y$"));
    }

    /**
     * 校验用户密码：优先使用 BCrypt 校验，兼容历史无盐 SM3 并在登录成功后自动无缝升级为 BCrypt。
     */
    private boolean verifyUserPassword(SysUser user, String rawPassword) {
        if (user == null || rawPassword == null) {
            return false;
        }

        String bcryptCandidate = isBcryptHash(user.getPasswordHash())
                ? user.getPasswordHash()
                : (isBcryptHash(user.getPasswordCipher()) ? user.getPasswordCipher() : null);
        if (bcryptCandidate != null) {
            try {
                if (passwordEncoder.matches(rawPassword, bcryptCandidate)) {
                    return true;
                }
            } catch (Exception ex) {
                log.warn("BCrypt match failed for user {}: {}", user.getUsername(), ex.getMessage());
            }
        }

        // 兼容历史 SM3 哈希，并在认证通过后自动升级为加盐 BCrypt
        String legacySm3 = null;
        if (user.getPasswordCipher() != null && !user.getPasswordCipher().isEmpty() && !isBcryptHash(user.getPasswordCipher())) {
            legacySm3 = user.getPasswordCipher();
        } else if (user.getPasswordHash() != null && !user.getPasswordHash().isEmpty() && !isBcryptHash(user.getPasswordHash())) {
            legacySm3 = user.getPasswordHash();
        }
        if (legacySm3 != null && SmUtils.sm3Matches(rawPassword, legacySm3)) {
            try {
                String upgraded = passwordEncoder.encode(rawPassword);
                user.setPasswordHash(upgraded);
                user.setPasswordCipher(upgraded);
                sysUserMapper.updateById(user);
                log.info("Upgraded legacy SM3 password hash to BCrypt for user {}", user.getUsername());
            } catch (Exception ex) {
                log.warn("BCrypt upgrade failed for user {}: {}", user.getUsername(), ex.getMessage());
            }
            return true;
        }
        return false;
    }

    public String login(String account, String encryptedPassword) {
        Map<String, Object> full = loginFull(account, encryptedPassword);
        return String.valueOf(full.get("token"));
    }

    public Map<String, Object> loginFull(String account, String encryptedPassword) {
        return loginFull(account, encryptedPassword, null);
    }

    /**
     * 账号密码登录（全量信息返回，按账号维度防爆破，支持 F4 TOTP 2FA 二次核验，JWT Subject 严格绑定 canonical username）
     */
    public Map<String, Object> loginFull(String account, String encryptedPassword, String totpCode) {
        if (account == null || account.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入登录账号");
        }
        if (encryptedPassword == null || encryptedPassword.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入密码");
        }
        final String searchAccount = account.trim();
        final String accountLockKey = "acct:" + searchAccount.toLowerCase(Locale.ROOT);
        checkAccountNotLocked(accountLockKey);

        String password = resolvePlainPassword(encryptedPassword);

        // 登录入口可输入用户名/手机号/邮箱/身份证号，但按格式确定查询列以减少碰撞面
        QueryWrapper<SysUser> lookup = new QueryWrapper<>();
        if (EMAIL_PATTERN.matcher(searchAccount).matches()) {
            lookup.eq("email", searchAccount.toLowerCase(Locale.ROOT));
        } else if (PHONE_PATTERN.matcher(searchAccount).matches()) {
            lookup.eq("phone", searchAccount);
        } else if (ID_CARD_PATTERN.matcher(searchAccount).matches()) {
            lookup.eq("id_card", searchAccount);
        } else {
            lookup.eq("username", searchAccount);
        }
        lookup.last("LIMIT 1");

        SysUser user = sysUserMapper.selectOne(lookup);
        if (user == null) {
            recordLoginFailure(accountLockKey);
            throw new BusinessException("A0400", "账号不存在或密码错误");
        }

        String userLockKey = "uid:" + user.getId();
        checkAccountNotLocked(userLockKey);

        if (user.getStatus() != null && user.getStatus() == 0) {
            throw new BusinessException("A0301", "该账号已被管理员冻结禁用，请联系系统管理员");
        }

        if (!verifyUserPassword(user, password)) {
            recordLoginFailure(accountLockKey);
            recordLoginFailure(userLockKey);
            throw new BusinessException("A0400", "账号不存在或密码错误");
        }

        // F4: 若用户已开启 TOTP 双因素认证，必须通过 6 位动态码或应急恢复码验证
        if (totpService != null && totpService.isTotpEnabled(user)) {
            if (totpCode == null || totpCode.trim().isEmpty()) {
                Map<String, Object> challenge = new HashMap<>();
                challenge.put("requires2fa", true);
                challenge.put("username", user.getUsername());
                challenge.put("message", "该账号已开启双因素认证 (2FA)，请输入验证器 6 位动态码或应急恢复码");
                return challenge;
            }
            if (!totpService.verifyUserCode(user, totpCode)) {
                recordLoginFailure(userLockKey);
                throw new BusinessException("A0400", "双因素动态验证码错误或已过期");
            }
        }

        clearLoginFailures(accountLockKey);
        clearLoginFailures(userLockKey);

        return issueSessionResponse(user);
    }

    private Map<String, Object> issueSessionResponse(SysUser user) {
        String canonicalUsername = user.getUsername() != null ? user.getUsername().trim() : "";
        if (canonicalUsername.isEmpty()) {
            throw new BusinessException("B0500", "账号数据异常：缺少规范用户名");
        }
        String realName = user.getRealName() != null && !user.getRealName().trim().isEmpty()
                ? user.getRealName().trim() : canonicalUsername;
        String token = jwtUtils.generateToken(canonicalUsername, realName);
        String refreshToken = jwtUtils.generateRefreshToken(canonicalUsername, realName);

        storeLoginTokenRedis(canonicalUsername, token);

        Map<String, Object> resp = new HashMap<>();
        resp.put("token", token);
        resp.put("refreshToken", refreshToken);
        resp.put("expiresIn", Math.max(60L, jwtUtils.getExpirationTime() / 1000L));
        resp.put("userId", user.getId());
        resp.put("username", canonicalUsername);
        resp.put("realName", realName);
        resp.put("role", user.getRole() != null ? user.getRole() : "DEV");
        resp.put("phone", user.getPhone());
        resp.put("email", user.getEmail());
        return resp;
    }

    /**
     * 使用有效 Refresh Token 轮换签发新的 Access Token 与 Refresh Token
     */
    public Map<String, Object> refreshSession(String refreshToken) {
        if (refreshToken == null || refreshToken.trim().isEmpty()) {
            throw new BusinessException("A0220", "刷新令牌不能为空，请重新登录");
        }
        ResolvedPrincipal resolved = jwtTokenResolver.resolveRefreshToken(refreshToken);
        if (resolved == null || resolved.getSysUser() == null) {
            throw new BusinessException("A0220", "登录会话已过期或已注销，请重新登录");
        }
        // 单次轮换：立即吊销旧 refresh token，防止重放
        jwtBlacklistService.addToBlacklist(refreshToken.trim(), resolved.getExpiresAt());
        if (resolved.getJti() != null) {
            jwtBlacklistService.blacklistJti(resolved.getJti(), resolved.getExpiresAt());
        }
        return issueSessionResponse(resolved.getSysUser());
    }

    /**
     * 多渠道用户注册（严格格式校验、跨列唯一性校验、生产关闭未验证自动注册、BCrypt 存密、JWT sub=canonical username）
     */
    public String register(RegisterRequestDTO req) {
        return register(req, null);
    }

    public String register(RegisterRequestDTO req, HttpServletRequest request) {
        if (!isSelfRegisterAllowed()) {
            throw new BusinessException("A0403", "系统已关闭员工自助注册，请联系管理员在「用户管理」中为您创建账号");
        }
        if (req == null) {
            throw new BusinessException("A0400", "注册参数不能为空");
        }
        String username = req.getUsername() != null && !req.getUsername().trim().isEmpty() ? req.getUsername().trim() : null;
        String realName = req.getRealName() != null && !req.getRealName().trim().isEmpty() ? req.getRealName().trim() : username;
        if (realName == null || realName.isEmpty()) {
            throw new BusinessException("A0400", "用户名或真实姓名不能为空");
        }
        String phone = req.getPhone() != null && !req.getPhone().trim().isEmpty() ? req.getPhone().trim() : null;
        String email = req.getEmail() != null && !req.getEmail().trim().isEmpty() ? req.getEmail().trim().toLowerCase(Locale.ROOT) : null;
        String idCard = req.getIdCard() != null && !req.getIdCard().trim().isEmpty() ? req.getIdCard().trim() : null;
        String rawPassword = (req.getPassword() != null && !req.getPassword().trim().isEmpty())
                ? resolvePlainPassword(req.getPassword().trim())
                : UUID.randomUUID().toString();
        if (req.getPassword() != null && !req.getPassword().trim().isEmpty() && rawPassword.length() < 6) {
            throw new BusinessException("A0400", "密码长度至少需 6 位");
        }

        String regType = req.getRegisterType() != null && !req.getRegisterType().trim().isEmpty()
                ? req.getRegisterType().trim().toUpperCase(Locale.ROOT)
                : (email != null && req.getCode() != null && !req.getCode().trim().isEmpty() ? "EMAIL"
                : (phone != null && req.getCode() != null && !req.getCode().trim().isEmpty() ? "PHONE" : "GAME"));

        int emailVerified = 0;
        int phoneVerified = 0;

        if ("EMAIL".equals(regType)) {
            if (email == null || !EMAIL_PATTERN.matcher(email).matches()) {
                throw new BusinessException("A0400", "请输入有效的电子邮箱地址用于接收安全注册验证码");
            }
            if (req.getCode() == null || req.getCode().trim().isEmpty()) {
                throw new BusinessException("A0400", "请输入发送到您邮箱的 6 位安全验证码");
            }
            if (!verificationCodeStore.verifyAndConsumeEmailCode(email, req.getCode().trim(), isDevShortcutAllowed(request))) {
                throw new BusinessException("A0400", "邮箱验证码错误或已失效，请重新获取并核验");
            }
            emailVerified = 1;
        } else if ("PHONE".equals(regType)) {
            if (!isSmsAvailable(request)) {
                throw new BusinessException("A0400", "系统未配置短信服务商，暂不支持手机号注册");
            }
            if (phone == null || !PHONE_PATTERN.matcher(phone).matches()) {
                throw new BusinessException("A0400", "请输入正确的 11 位手机号码");
            }
            if (req.getCode() == null || req.getCode().trim().isEmpty()) {
                throw new BusinessException("A0400", "请输入手机短信验证码");
            }
            if (!verificationCodeStore.verifyAndConsumeSmsCode(phone, req.getCode().trim(), isDevShortcutAllowed(request))) {
                throw new BusinessException("A0400", "手机短信验证码错误或已失效，请重新获取");
            }
            phoneVerified = 1;
        } else {
            // GAME / ACCOUNT 未验证免密注册默认关闭，仅当显式配置 wmdb.auth.allow-unverified-register=true 时开放
            if (!allowUnverifiedRegister) {
                throw new BusinessException("A0403", "当前系统已关闭免验证快速注册，请使用邮箱或手机验证码完成注册");
            }
        }

        // 严格格式校验 phone / email / idCard（杜绝把 "admin" 等用户名塞入 idCard/phone）
        if (phone != null && !PHONE_PATTERN.matcher(phone).matches()) {
            throw new BusinessException("A0400", "手机号格式不合法，请输入 11 位有效手机号");
        }
        if (email != null && !EMAIL_PATTERN.matcher(email).matches()) {
            throw new BusinessException("A0400", "电子邮箱格式不合法");
        }
        if (idCard != null && !ID_CARD_PATTERN.matcher(idCard).matches()) {
            throw new BusinessException("A0400", "身份证号码格式不合法，请输入 18 位有效居民身份证号");
        }

        // 生成或严格校验 username（必须以英文字母开头，杜绝与手机号/身份证号碰撞，且禁止保留名）
        if (username == null || username.isEmpty()) {
            if (phone != null) {
                username = "u_" + phone;
            } else if (email != null) {
                String prefix = email.split("@")[0].replaceAll("[^a-zA-Z0-9_.-]", "");
                username = (prefix.length() >= 3 && Character.isLetter(prefix.charAt(0)))
                        ? prefix.substring(0, Math.min(prefix.length(), 28))
                        : ("u_" + System.currentTimeMillis());
            } else {
                username = "u_" + System.currentTimeMillis();
            }
        }
        if (!USERNAME_PATTERN.matcher(username).matches()) {
            throw new BusinessException("A0400", "用户名格式不合法：须以字母开头，仅含字母/数字/下划线/点/连字符，长度 3~32 位");
        }
        if (RESERVED_USERNAMES.contains(username.toLowerCase(Locale.ROOT))) {
            throw new BusinessException("A0400", "该用户名为系统保留账号，禁止注册");
        }

        // 跨列全局唯一性校验：任意待注册标识均不得命中已有用户的 username/phone/id_card/email 任意一列
        Set<String> allIdentifiers = new LinkedHashSet<>();
        allIdentifiers.add(username);
        if (phone != null) allIdentifiers.add(phone);
        if (idCard != null) allIdentifiers.add(idCard);
        if (email != null) allIdentifiers.add(email);

        Long existCount = sysUserMapper.selectCount(new QueryWrapper<SysUser>()
                .in("username", allIdentifiers)
                .or().in("phone", allIdentifiers)
                .or().in("id_card", allIdentifiers)
                .or().in("email", allIdentifiers));
        if (existCount != null && existCount > 0) {
            throw new BusinessException("A0400", "该用户名、手机号、身份证号或邮箱已被注册");
        }

        licenseService.checkUserQuota();
        String bcryptHash = passwordEncoder.encode(rawPassword);

        SysUser newUser = new SysUser();
        newUser.setTenantId("1");
        newUser.setUsername(username);
        newUser.setRealName(realName);
        newUser.setIdCard(idCard);
        newUser.setPhone(phone);
        newUser.setEmail(email);
        newUser.setPasswordHash(bcryptHash);
        newUser.setPasswordCipher(bcryptHash);
        newUser.setRole("DEV");
        newUser.setResourceGroup(req.getResourceGroup() != null && !req.getResourceGroup().trim().isEmpty()
                ? req.getResourceGroup().trim() : "默认核心业务资源组");
        newUser.setStatus(1);
        newUser.setEmailVerified(emailVerified);
        newUser.setPhoneVerified(phoneVerified);

        sysUserMapper.insert(newUser);

        // JWT Subject 严格绑定 canonical username
        return jwtUtils.generateToken(username, realName);
    }

    /**
     * 通过邮箱或手机验证码重置登录密码（使用 BCrypt 哈希存储）
     */
    public void resetPasswordWithEmail(String target, String code, String newPassword) {
        resetPasswordWithEmail(target, code, newPassword, null);
    }

    public void resetPasswordWithEmail(String target, String code, String newPassword, HttpServletRequest request) {
        if (target == null || target.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入绑定的电子邮箱或手机号码");
        }
        if (code == null || code.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入收到的 6 位安全验证码");
        }
        if (newPassword == null || newPassword.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入新密码");
        }

        String trimCode = code.trim();
        String trimTarget = target.trim();
        boolean isEmail = trimTarget.contains("@");
        boolean devLocalMock = isDevShortcutAllowed(request);

        List<SysUser> users;
        if (isEmail) {
            String trimEmail = trimTarget.toLowerCase(Locale.ROOT);
            if (!EMAIL_PATTERN.matcher(trimEmail).matches()) {
                throw new BusinessException("A0400", "请输入有效的电子邮箱地址");
            }
            String resetLockKey = "reset:email:" + trimEmail;
            checkAccountNotLocked(resetLockKey);
            if (!verificationCodeStore.verifyAndConsumeEmailCode(trimEmail, trimCode, devLocalMock)) {
                int failures = recordLoginFailure(resetLockKey);
                if (failures >= MAX_LOGIN_FAILURES) {
                    verificationCodeStore.invalidateEmailCode(trimEmail);
                }
                throw new BusinessException("A0400", "邮箱验证码错误或已失效，请重新获取");
            }
            clearLoginFailures(resetLockKey);
            users = sysUserMapper.selectList(new QueryWrapper<SysUser>().eq("email", trimEmail));
            if (users == null || users.isEmpty()) {
                throw new BusinessException("A0404", "未找到与该邮箱绑定的系统账号");
            }
        } else {
            if (!PHONE_PATTERN.matcher(trimTarget).matches()) {
                throw new BusinessException("A0400", "请输入正确的 11 位手机号码或电子邮箱");
            }
            String resetLockKey = "reset:phone:" + trimTarget;
            checkAccountNotLocked(resetLockKey);
            if (!verificationCodeStore.verifyAndConsumeSmsCode(trimTarget, trimCode, devLocalMock)) {
                int failures = recordLoginFailure(resetLockKey);
                if (failures >= MAX_LOGIN_FAILURES) {
                    verificationCodeStore.invalidateSmsCode(trimTarget);
                }
                throw new BusinessException("A0400", "手机短信验证码错误或已失效，请重新获取");
            }
            clearLoginFailures(resetLockKey);
            users = sysUserMapper.selectList(new QueryWrapper<SysUser>().eq("phone", trimTarget));
            if (users == null || users.isEmpty()) {
                throw new BusinessException("A0404", "未找到与该手机号绑定的系统账号");
            }
        }

        String password = resolvePlainPassword(newPassword.trim());
        if (password.length() < 6) {
            throw new BusinessException("A0400", "新密码长度至少需 6 位");
        }

        String bcryptHash = passwordEncoder.encode(password);
        for (SysUser user : users) {
            user.setPasswordHash(bcryptHash);
            user.setPasswordCipher(bcryptHash);
            if (isEmail) {
                user.setEmailVerified(1);
            } else {
                user.setPhoneVerified(1);
            }
            sysUserMapper.updateById(user);
            userService.syncUserToFwptAuth(user, bcryptHash);
            userService.revokeUserSessionsEverywhere(user);
        }
    }

    /**
     * 退出登录：仅将验签通过且未过期的合法 Bearer Token 加入有界黑名单，拒绝无效垃圾令牌 DoS 灌水
     */
    public void logout(String authHeader) {
        String token = jwtTokenResolver.extractBearerToken(authHeader);
        if (token == null) {
            return;
        }
        ResolvedPrincipal resolved = jwtTokenResolver.resolve(token);
        if (resolved == null) {
            // 严禁将未通过签名校验或已过期的任意字符串写入内存/Redis黑名单
            return;
        }
        Date exp = resolved.getExpiresAt();
        if (exp == null || exp.getTime() > System.currentTimeMillis()) {
            jwtBlacklistService.addToBlacklist(token, exp);
            if (resolved.getJti() != null) {
                jwtBlacklistService.blacklistJti(resolved.getJti(), exp);
            }
        }
        if (resolved.getSid() != null) {
            userService.revokeFwptAuthSessionBySid(resolved.getSid());
        }
        jwtBlacklistService.revokeLoginTokenRedis(resolved.getPrincipal());
        if (resolved.getSysUser() != null) {
            for (String id : JwtBlacklistService.collectUserIdentifiers(resolved.getSysUser())) {
                jwtBlacklistService.revokeLoginTokenRedis(id);
            }
        }
        try {
            if (redisTemplate != null && resolved.getPrincipal() != null) {
                redisTemplate.delete("login_token:" + resolved.getPrincipal());
            }
        } catch (Exception ignored) {
        }
    }

    public void logout(String authHeader, String refreshToken) {
        logout(authHeader);
        if (refreshToken != null && !refreshToken.trim().isEmpty()) {
            ResolvedPrincipal ref = jwtTokenResolver.resolveRefreshToken(refreshToken);
            if (ref != null) {
                jwtBlacklistService.addToBlacklist(refreshToken.trim(), ref.getExpiresAt());
                if (ref.getJti() != null) {
                    jwtBlacklistService.blacklistJti(ref.getJti(), ref.getExpiresAt());
                }
            }
        }
    }

    /**
     * 获取当前登录用户的详细信息、所属角色与可使用的功能页签权限列表（严格 RBAC，无硬编码特权账号）
     */
    public Map<String, Object> getCurrentUserInfo(String authHeader) {
        String token = jwtTokenResolver.extractBearerToken(authHeader);
        if (token == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        ResolvedPrincipal resolved = jwtTokenResolver.resolve(token);
        if (resolved == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        String canonicalUsername = resolved.getPrincipal();
        String realName = resolved.getRealName();
        SysUser user = resolved.getSysUser();
        if (user == null) {
            user = sysUserMapper.selectOne(new QueryWrapper<SysUser>()
                    .eq("username", canonicalUsername)
                    .last("LIMIT 1"));
        }

        String roleStr = (user != null && user.getRole() != null) ? user.getRole() : "DEV";
        List<String> roles = userDisplayNameService.parseRoles(roleStr);
        String username = (user != null && user.getUsername() != null) ? user.getUsername() : canonicalUsername;
        String name = (user != null && user.getRealName() != null) ? user.getRealName() : realName;
        String resourceGroupStr = (user != null && user.getResourceGroup() != null) ? user.getResourceGroup() : "默认核心业务资源组";
        List<String> resourceGroups = userDisplayNameService.parseResourceGroups(resourceGroupStr);

        List<String> permissions;
        if (user != null && user.getPermissions() != null && !user.getPermissions().trim().isEmpty()) {
            permissions = userDisplayNameService.parsePermissions(user.getPermissions());
        } else {
            Set<String> combined = new LinkedHashSet<>();
            for (String r : roles) {
                combined.addAll(sysRoleService.getPermissionsByRole(r));
            }
            permissions = combined.contains("*") ? List.of("*") : new ArrayList<>(combined);
        }

        // 严格基于 RBAC 角色判断，彻底移除 testadmin1/2/3/test_auditor 硬编码后门
        boolean isAdmin = roles.contains("ADMIN") || roles.contains("SUPER_ADMIN");
        boolean isDba = isAdmin || roles.contains("DBA");
        boolean isDevLead = isAdmin || roles.contains("DEV_LEAD") || roles.contains("LEAD");
        boolean isAuditor = isAdmin || roles.contains("AUDITOR");

        Map<String, Object> info = new HashMap<>();
        info.put("id", user != null ? user.getId() : null);
        info.put("username", username);
        info.put("realName", name);
        info.put("idCard", user != null ? user.getIdCard() : null);
        info.put("phone", user != null ? user.getPhone() : null);
        info.put("email", user != null ? user.getEmail() : null);
        info.put("wechat", user != null ? user.getWechat() : null);
        info.put("workWechat", user != null ? user.getWorkWechat() : null);
        info.put("dingtalk", user != null ? user.getDingtalk() : null);
        info.put("feishu", user != null ? user.getFeishu() : null);
        info.put("department", user != null ? user.getDepartment() : null);
        info.put("jobNo", user != null ? user.getJobNo() : null);
        info.put("notificationPrefs", user != null ? user.getNotificationPrefs() : null);
        info.put("ticketDataScope", user != null ? user.getTicketDataScope() : null);
        info.put("role", String.join(", ", roles));
        info.put("roles", roles);
        info.put("resourceGroups", resourceGroups);
        info.put("permissions", permissions);
        info.put("isAdmin", isAdmin);
        info.put("isDba", isDba);
        info.put("isDevLead", isDevLead);
        info.put("isAuditor", isAuditor);
        return info;
    }

    private void checkAccountNotLocked(String key) {
        Integer failures = accountFailureCache.get(key);
        if (failures != null && failures >= MAX_LOGIN_FAILURES) {
            throw new BusinessException("A0429", "账号连续登录失败次数过多，已临时锁定 15 分钟，请稍后再试");
        }
        if (redisTemplate != null) {
            try {
                Object val = redisTemplate.opsForValue().get("login_fail:" + key);
                if (val != null && Integer.parseInt(val.toString()) >= MAX_LOGIN_FAILURES) {
                    accountFailureCache.put(key, MAX_LOGIN_FAILURES, LOCKOUT_WINDOW_MILLIS);
                    throw new BusinessException("A0429", "账号连续登录失败次数过多，已临时锁定 15 分钟，请稍后再试");
                }
            } catch (BusinessException be) {
                throw be;
            } catch (Exception ignored) {
            }
        }
    }

    private int recordLoginFailure(String key) {
        Integer count = accountFailureCache.merge(key, 1, LOCKOUT_WINDOW_MILLIS, Integer::sum);
        int effectiveCount = count != null ? count : 1;
        if (redisTemplate != null) {
            try {
                String rKey = "login_fail:" + key;
                Long next = redisTemplate.opsForValue().increment(rKey);
                if (next != null) {
                    if (next == 1L) {
                        redisTemplate.expire(rKey, 15, TimeUnit.MINUTES);
                    }
                    effectiveCount = Math.max(effectiveCount, next.intValue());
                }
            } catch (Exception ignored) {
            }
        }
        if (effectiveCount >= MAX_LOGIN_FAILURES) {
            log.warn("[AuthSecurity] Account temporarily locked after {} failed attempts: {}", effectiveCount, key);
        }
        return effectiveCount;
    }

    private void clearLoginFailures(String key) {
        accountFailureCache.remove(key);
        if (redisTemplate != null) {
            try {
                redisTemplate.delete("login_fail:" + key);
            } catch (Exception ignored) {
            }
        }
    }

    private void storeLoginTokenRedis(String canonicalUsername, String token) {
        if (redisTemplate == null) return;
        try {
            redisTemplate.opsForValue().set("login_token:" + canonicalUsername, token, 24, TimeUnit.HOURS);
        } catch (Exception e) {
            log.debug("Redis login_token write skipped: {}", e.getMessage());
        }
    }
}
