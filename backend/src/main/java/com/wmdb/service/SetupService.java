package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.SysUser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 首次安装向导：系统中还没有任何启用的管理员时，允许凭一次性安装口令创建第一个管理员。
 * <p>
 * 安装口令在启动时生成，打印在后端日志并写入数据目录的 setup-token 文件，只有能看到服务器的人才能拿到；
 * 管理员创建成功后口令立即作废，接口随之关闭。也可以通过环境变量 WMDB_SETUP_TOKEN 预先指定口令。
 * </p>
 */
@Slf4j
@Service
@Order(20)
public class SetupService implements ApplicationRunner {

    static final String TOKEN_FILE = "setup-token";
    /** 历史上误提交到代码仓库的默认安装口令，检测到时强制失效并重新生成 */
    static final Set<String> COMPROMISED_TOKENS = Set.of("P5FL-5BYQ-65DE-TB6D");
    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_.-]{2,31}$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String TOKEN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private final DataSource dataSource;
    private final SysUserMapper sysUserMapper;
    private final PasswordEncoder passwordEncoder;
    private final Path dataDir;
    private final String presetToken;

    public SetupService(DataSource dataSource,
                        SysUserMapper sysUserMapper,
                        PasswordEncoder passwordEncoder,
                        @Value("${wmdb.data-dir:./data}") String dataDir,
                        @Value("${wmdb.setup.token:}") String presetToken) {
        this.dataSource = dataSource;
        this.sysUserMapper = sysUserMapper;
        this.passwordEncoder = passwordEncoder;
        this.dataDir = Paths.get(dataDir);
        this.presetToken = presetToken == null ? "" : presetToken.trim();
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!isSetupRequired()) {
            deleteTokenFile();
            return;
        }
        String token = currentToken();
        log.warn("==================================================================");
        log.warn(" 尚未创建管理员。请在浏览器打开 Pacer 登录页，点击「初始化管理员」，");
        log.warn(" 并输入安装口令：{}", presetToken.isEmpty() ? token : "（使用环境变量 WMDB_SETUP_TOKEN 中的值）");
        log.warn(" 口令同时保存在 {}", dataDir.resolve(TOKEN_FILE).toAbsolutePath());
        log.warn("==================================================================");
    }

    /**
     * 是否还没有任何启用的管理员账号。直接走 JDBC，避免多租户过滤影响判断。
     */
    public boolean isSetupRequired() {
        try (Connection c = dataSource.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sys_user WHERE status = 1 AND role IN ('ADMIN','SUPER_ADMIN')")) {
            return rs.next() && rs.getLong(1) == 0;
        } catch (Exception e) {
            // 无法确认时一律视为不需要初始化，保证接口默认关闭
            log.debug("检查管理员账号失败：{}", e.getMessage());
            return false;
        }
    }

    public synchronized SysUser initAdmin(String setupToken, String username, String realName, String email, String encryptedPassword) {
        if (!isSetupRequired()) {
            throw new BusinessException("A0400", "系统已有管理员，初始化入口已关闭");
        }
        String expected = presetToken.isEmpty() ? readTokenFile() : presetToken;
        if (expected != null && COMPROMISED_TOKENS.contains(expected.trim().toUpperCase(Locale.ROOT))) {
            log.warn("检测到已失效的历史仓库泄露安装口令，正在作废并重新生成随机口令");
            deleteTokenFile();
            currentToken();
            throw new BusinessException("A0400", "原安装口令属于历史泄露文件已强制失效，系统已重新生成新口令，请查看后端日志或数据目录中的 setup-token 文件");
        }
        if (expected == null || expected.isEmpty() || setupToken == null
                || COMPROMISED_TOKENS.contains(setupToken.trim().toUpperCase(Locale.ROOT))
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                setupToken.trim().toUpperCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException("A0400", "安装口令不正确，请查看后端启动日志或数据目录中的 setup-token 文件");
        }
        String u = username == null ? "" : username.trim();
        if (!USERNAME_PATTERN.matcher(u).matches()) {
            throw new BusinessException("A0400", "用户名须以字母开头，仅含字母、数字、下划线、点或连字符，长度 3~32 位");
        }
        String mail = email == null || email.isBlank() ? null : email.trim().toLowerCase(Locale.ROOT);
        if (mail != null && !EMAIL_PATTERN.matcher(mail).matches()) {
            throw new BusinessException("A0400", "邮箱格式不正确");
        }
        if (encryptedPassword == null || encryptedPassword.isBlank()) {
            throw new BusinessException("A0400", "请设置管理员密码");
        }
        String raw = AuthService.resolvePlainPassword(encryptedPassword.trim());
        validatePasswordStrength(raw);

        Long exist = sysUserMapper.selectCount(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<SysUser>()
                .eq("username", u).or(mail != null, q -> q.eq("email", mail)));
        if (exist != null && exist > 0) {
            throw new BusinessException("A0400", "该用户名或邮箱已被使用");
        }

        String hash = passwordEncoder.encode(raw);
        SysUser admin = new SysUser();
        admin.setTenantId("1");
        admin.setUsername(u);
        admin.setRealName(realName == null || realName.isBlank() ? u : realName.trim());
        admin.setEmail(mail);
        admin.setRole("ADMIN");
        admin.setStatus(1);
        admin.setPasswordHash(hash);
        admin.setPasswordCipher(hash);
        admin.setResourceGroup("默认核心业务资源组");
        admin.setEmailVerified(0);
        admin.setPhoneVerified(0);
        sysUserMapper.insert(admin);
        deleteTokenFile();
        log.info("首次安装：已创建管理员 {}，初始化入口已关闭", u);
        return admin;
    }

    static void validatePasswordStrength(String raw) {
        if (raw == null || raw.length() < 10) {
            throw new BusinessException("A0400", "管理员密码至少 10 位");
        }
        int classes = 0;
        if (raw.chars().anyMatch(Character::isUpperCase)) classes++;
        if (raw.chars().anyMatch(Character::isLowerCase)) classes++;
        if (raw.chars().anyMatch(Character::isDigit)) classes++;
        if (raw.chars().anyMatch(ch -> !Character.isLetterOrDigit(ch))) classes++;
        if (classes < 3) {
            throw new BusinessException("A0400", "管理员密码需包含大写字母、小写字母、数字、符号中的至少三类");
        }
    }

    String currentToken() {
        if (!presetToken.isEmpty()) {
            return presetToken;
        }
        String existing = readTokenFile();
        if (existing != null && !existing.isEmpty()) {
            if (!COMPROMISED_TOKENS.contains(existing)) {
                return existing;
            }
            log.warn("检测到历史上误提交至代码仓库的旧安装口令文件 {}，将立即作废并重新生成随机安装口令",
                    dataDir.resolve(TOKEN_FILE).toAbsolutePath());
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            if (i > 0 && i % 4 == 0) sb.append('-');
            sb.append(TOKEN_ALPHABET.charAt(RANDOM.nextInt(TOKEN_ALPHABET.length())));
        }
        String token = sb.toString();
        try {
            Files.createDirectories(dataDir);
            Files.writeString(dataDir.resolve(TOKEN_FILE), token + System.lineSeparator(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("无法写入安装口令文件：{}。请改用环境变量 WMDB_SETUP_TOKEN 指定口令", e.getMessage());
            return null;
        }
        return token;
    }

    private String readTokenFile() {
        Path file = dataDir.resolve(TOKEN_FILE);
        try {
            return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8).trim().toUpperCase(Locale.ROOT) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private void deleteTokenFile() {
        try {
            Files.deleteIfExists(dataDir.resolve(TOKEN_FILE));
        } catch (IOException ignored) {
            // 删除失败不影响使用：管理员已存在时接口本身已关闭
        }
    }
}
