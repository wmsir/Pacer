package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.ChangePasswordRequestDTO;
import com.wmdb.model.PageResultDTO;
import com.wmdb.model.SysUser;
import com.wmdb.model.SysUserDTO;
import com.wmdb.model.UserProfileUpdateDTO;
import com.wmdb.security.JwtBlacklistService;
import com.wmdb.security.SmUtils;
import com.wmdb.security.VerificationCodeStore;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 系统用户业务服务
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserService {

    private static final Pattern PHONE_PATTERN = Pattern.compile("^1[3-9]\\d{9}$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final int MAX_PAGE_SIZE = 100;

    private final SysUserMapper sysUserMapper;
    private final DataSource dataSource;
    private final UserDisplayNameService userDisplayNameService;
    private final JwtBlacklistService jwtBlacklistService;
    private final VerificationCodeStore verificationCodeStore;
    private final PasswordEncoder passwordEncoder;

    @Value("${spring.profiles.active:prod}")
    private String activeProfile;

    private boolean isDevEnvironment() {
        if (activeProfile == null) return false;
        return Arrays.stream(activeProfile.split(","))
                .map(String::trim)
                .anyMatch(p -> "dev".equalsIgnoreCase(p) || "local".equalsIgnoreCase(p));
    }

    @PostConstruct
    public void initUserColumns() {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData md = conn.getMetaData();
            String catalog = conn.getCatalog();
            String schema = conn.getSchema();

            Set<String> existingCols = new HashSet<>();
            try (ResultSet rs = md.getColumns(catalog, schema, "sys_user", "%")) {
                while (rs.next()) {
                    existingCols.add(rs.getString("COLUMN_NAME").toLowerCase());
                }
            }

            try (Statement stmt = conn.createStatement()) {
                if (!existingCols.contains("resource_group")) {
                    stmt.execute("ALTER TABLE sys_user ADD COLUMN resource_group VARCHAR(500);");
                } else {
                    try { stmt.execute("ALTER TABLE sys_user MODIFY COLUMN resource_group VARCHAR(500);"); } catch (Exception ignored) {}
                }
                try { stmt.execute("ALTER TABLE sys_user MODIFY COLUMN role VARCHAR(1000);"); } catch (Exception ignored) {}
                if (!existingCols.contains("email")) stmt.execute("ALTER TABLE sys_user ADD COLUMN email VARCHAR(100);");
                if (!existingCols.contains("permissions")) stmt.execute("ALTER TABLE sys_user ADD COLUMN permissions TEXT;");
                if (!existingCols.contains("wechat")) stmt.execute("ALTER TABLE sys_user ADD COLUMN wechat VARCHAR(100);");
                if (!existingCols.contains("work_wechat")) stmt.execute("ALTER TABLE sys_user ADD COLUMN work_wechat VARCHAR(100);");
                if (!existingCols.contains("dingtalk")) stmt.execute("ALTER TABLE sys_user ADD COLUMN dingtalk VARCHAR(100);");
                if (!existingCols.contains("feishu")) stmt.execute("ALTER TABLE sys_user ADD COLUMN feishu VARCHAR(100);");
                if (!existingCols.contains("department")) stmt.execute("ALTER TABLE sys_user ADD COLUMN department VARCHAR(100);");
                if (!existingCols.contains("job_no")) stmt.execute("ALTER TABLE sys_user ADD COLUMN job_no VARCHAR(100);");
                if (!existingCols.contains("notification_prefs")) stmt.execute("ALTER TABLE sys_user ADD COLUMN notification_prefs VARCHAR(1000);");
                if (!existingCols.contains("ticket_data_scope")) stmt.execute("ALTER TABLE sys_user ADD COLUMN ticket_data_scope VARCHAR(50);");
            }
        } catch (Exception e) {
            log.warn("Init sys_user columns exception: {}", e.getMessage());
        }
    }

    /**
     * 严格按规范唯一 username 查询已认证用户（禁止 phone / id_card 多列碰撞反查）
     */
    public SysUser getUserByIdentifier(String username) {
        if (username == null || username.trim().isEmpty()) {
            return null;
        }
        return sysUserMapper.selectOne(new QueryWrapper<SysUser>()
                .eq("username", username.trim())
                .last("LIMIT 1"));
    }

    public SysUserDTO getCurrentUserProfile(String username) {
        SysUser user = getUserByIdentifier(username);
        if (user == null) {
            throw new BusinessException("A0404", "用户不存在或登录已失效");
        }
        List<SysUserDTO> dtos = userDisplayNameService.formatUserList(List.of(user));
        return dtos.isEmpty() ? null : dtos.get(0);
    }

    /**
     * 修改个人资料：变更手机号或邮箱时强制验证码核验与跨列唯一性防重
     */
    public void updateCurrentUserProfile(String username, UserProfileUpdateDTO req) {
        SysUser user = getUserByIdentifier(username);
        if (user == null) {
            throw new BusinessException("A0404", "用户不存在或登录已失效");
        }
        if (req == null) {
            return;
        }
        if (req.getRealName() != null && !req.getRealName().trim().isEmpty()) {
            user.setRealName(req.getRealName().trim());
        }

        if (req.getPhone() != null) {
            String newPhone = req.getPhone().trim();
            String oldPhone = user.getPhone() != null ? user.getPhone().trim() : "";
            if (!newPhone.equals(oldPhone)) {
                if (!newPhone.isEmpty()) {
                    if (!PHONE_PATTERN.matcher(newPhone).matches()) {
                        throw new BusinessException("A0400", "手机号格式不合法，请输入 11 位有效手机号");
                    }
                    if (!verificationCodeStore.verifyAndConsumeSmsCode(newPhone, req.getPhoneCode(), isDevEnvironment())) {
                        throw new BusinessException("A0400", "修改绑定手机号需先完成短信验证码核验");
                    }
                    Long dup = sysUserMapper.selectCount(new QueryWrapper<SysUser>()
                            .ne("id", user.getId())
                            .and(w -> w.eq("phone", newPhone).or().eq("username", newPhone).or().eq("id_card", newPhone)));
                    if (dup != null && dup > 0) {
                        throw new BusinessException("A0400", "该手机号已被其他账号绑定");
                    }
                    user.setPhone(newPhone);
                    user.setPhoneVerified(1);
                } else {
                    user.setPhone("");
                    user.setPhoneVerified(0);
                }
            }
        }

        if (req.getEmail() != null) {
            String newEmail = req.getEmail().trim().toLowerCase(Locale.ROOT);
            String oldEmail = user.getEmail() != null ? user.getEmail().trim().toLowerCase(Locale.ROOT) : "";
            if (!newEmail.equals(oldEmail)) {
                if (!newEmail.isEmpty()) {
                    if (!EMAIL_PATTERN.matcher(newEmail).matches()) {
                        throw new BusinessException("A0400", "电子邮箱格式不合法");
                    }
                    if (!verificationCodeStore.verifyAndConsumeEmailCode(newEmail, req.getEmailCode(), isDevEnvironment())) {
                        throw new BusinessException("A0400", "修改绑定邮箱需先完成邮箱验证码核验");
                    }
                    Long dup = sysUserMapper.selectCount(new QueryWrapper<SysUser>()
                            .ne("id", user.getId())
                            .and(w -> w.eq("email", newEmail).or().eq("username", newEmail)));
                    if (dup != null && dup > 0) {
                        throw new BusinessException("A0400", "该邮箱已被其他账号绑定");
                    }
                    user.setEmail(newEmail);
                    user.setEmailVerified(1);
                } else {
                    user.setEmail("");
                    user.setEmailVerified(0);
                }
            }
        }

        if (req.getWechat() != null) user.setWechat(req.getWechat().trim());
        if (req.getWorkWechat() != null) user.setWorkWechat(req.getWorkWechat().trim());
        if (req.getDingtalk() != null) user.setDingtalk(req.getDingtalk().trim());
        if (req.getFeishu() != null) user.setFeishu(req.getFeishu().trim());
        if (req.getDepartment() != null) user.setDepartment(req.getDepartment().trim());
        if (req.getJobNo() != null) user.setJobNo(req.getJobNo().trim());
        if (req.getNotificationPrefs() != null) user.setNotificationPrefs(req.getNotificationPrefs().trim());

        sysUserMapper.updateById(user);
        syncUserToFwptAuth(user, null);
    }

    /**
     * 非阻塞同步个人资料、状态与密码变更到统一认证中心库 fwpt_auth
     */
    public void syncUserToFwptAuth(SysUser user, String newPasswordHash) {
        if (user == null || user.getId() == null) {
            return;
        }
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fwpt_auth.auth_user " +
                    "SET display_name = COALESCE(NULLIF(?, ''), display_name), " +
                    "    email = NULLIF(?, ''), " +
                    "    phone = NULLIF(?, ''), " +
                    "    status = COALESCE(?, status), " +
                    "    updated_at = NOW() " +
                    "WHERE legacy_oneid_id = ?")) {
                ps.setString(1, user.getRealName() != null ? user.getRealName().trim() : "");
                ps.setString(2, user.getEmail() != null ? user.getEmail().trim() : "");
                ps.setString(3, user.getPhone() != null ? user.getPhone().trim() : "");
                if (user.getStatus() != null) {
                    ps.setInt(4, user.getStatus());
                } else {
                    ps.setNull(4, java.sql.Types.INTEGER);
                }
                ps.setLong(5, user.getId());
                ps.executeUpdate();
            }
            if (newPasswordHash != null && !newPasswordHash.isEmpty()) {
                String alg = newPasswordHash.startsWith("$2") ? "BCRYPT" : "SM3";
                try (PreparedStatement psCred = conn.prepareStatement(
                        "UPDATE fwpt_auth.auth_credential " +
                        "SET secret_hash = ?, legacy_alg = ?, updated_at = NOW() " +
                        "WHERE user_id = (SELECT id FROM fwpt_auth.auth_user WHERE legacy_oneid_id = ? LIMIT 1) " +
                        "  AND cred_type IN ('USERNAME', 'EMAIL', 'PHONE')")) {
                    psCred.setString(1, newPasswordHash);
                    psCred.setString(2, alg);
                    psCred.setLong(3, user.getId());
                    psCred.executeUpdate();
                }
            }
        } catch (Exception ex) {
            log.warn("Non-blocking sync to fwpt_auth failed for user {}: {}", user.getUsername(), ex.getMessage());
        }
    }

    public void revokeUserSessionsEverywhere(SysUser user) {
        if (user == null) {
            return;
        }
        jwtBlacklistService.revokeUserTokens(user);
        if (user.getId() == null && (user.getUsername() == null || user.getUsername().trim().isEmpty())) {
            return;
        }
        try (Connection conn = dataSource.getConnection()) {
            String authUserId = null;
            if (user.getId() != null) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id FROM fwpt_auth.auth_user WHERE legacy_oneid_id = ? LIMIT 1")) {
                    ps.setLong(1, user.getId());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            authUserId = rs.getString("id");
                        }
                    }
                }
            }
            if ((authUserId == null || authUserId.trim().isEmpty())
                    && user.getUsername() != null && !user.getUsername().trim().isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id FROM fwpt_auth.auth_user WHERE username = ? LIMIT 1")) {
                    ps.setString(1, user.getUsername().trim());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            authUserId = rs.getString("id");
                        }
                    }
                }
            }
            if (authUserId != null && !authUserId.trim().isEmpty()) {
                String trimmedAuthUserId = authUserId.trim();
                jwtBlacklistService.revokeUserTokens(List.of(trimmedAuthUserId));
                List<String> activeSids = new ArrayList<>();
                try (PreparedStatement psSid = conn.prepareStatement(
                        "SELECT sid FROM fwpt_auth.auth_session WHERE user_id = ? AND revoked = 0")) {
                    psSid.setString(1, trimmedAuthUserId);
                    try (ResultSet rsSid = psSid.executeQuery()) {
                        while (rsSid.next()) {
                            String sid = rsSid.getString("sid");
                            if (sid != null && !sid.trim().isEmpty()) {
                                activeSids.add(sid.trim());
                            }
                        }
                    }
                }
                try (PreparedStatement psRevSess = conn.prepareStatement(
                        "UPDATE fwpt_auth.auth_session SET revoked = 1 WHERE user_id = ? AND revoked = 0")) {
                    psRevSess.setString(1, trimmedAuthUserId);
                    psRevSess.executeUpdate();
                }
                try (PreparedStatement psRevRefresh = conn.prepareStatement(
                        "UPDATE fwpt_auth.auth_refresh_token SET revoked = 1 WHERE user_id = ? AND revoked = 0")) {
                    psRevRefresh.setString(1, trimmedAuthUserId);
                    psRevRefresh.executeUpdate();
                }
                for (String sid : activeSids) {
                    jwtBlacklistService.revokeSsoSessionRedis(sid);
                }
            }
        } catch (Exception ex) {
            log.warn("Non-blocking fwpt_auth session revocation failed for user {}: {}", user.getUsername(), ex.getMessage());
        }
    }

    public void revokeFwptAuthSessionBySid(String sid) {
        if (sid == null || sid.trim().isEmpty()) {
            return;
        }
        String trimmedSid = sid.trim();
        jwtBlacklistService.revokeSsoSessionRedis(trimmedSid);
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement psSess = conn.prepareStatement(
                    "UPDATE fwpt_auth.auth_session SET revoked = 1 WHERE sid = ?")) {
                psSess.setString(1, trimmedSid);
                psSess.executeUpdate();
            }
            try (PreparedStatement psRefresh = conn.prepareStatement(
                    "UPDATE fwpt_auth.auth_refresh_token SET revoked = 1 WHERE sid = ?")) {
                psRefresh.setString(1, trimmedSid);
                psRefresh.executeUpdate();
            }
        } catch (Exception ex) {
            log.warn("Non-blocking fwpt_auth sid revocation failed for sid={}: {}", trimmedSid, ex.getMessage());
        }
    }

    public void disableUserInFwptAuth(Long legacyOneidId) {
        if (legacyOneidId == null) {
            return;
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE fwpt_auth.auth_user SET status = 0, updated_at = NOW() WHERE legacy_oneid_id = ?")) {
            ps.setLong(1, legacyOneidId);
            ps.executeUpdate();
        } catch (Exception ex) {
            log.warn("Non-blocking disable fwpt_auth user {} failed: {}", legacyOneidId, ex.getMessage());
        }
    }

    private static boolean isBcryptHash(String value) {
        return value != null && (value.startsWith("$2a$") || value.startsWith("$2b$") || value.startsWith("$2y$"));
    }

    public void changeCurrentUserPassword(String username, ChangePasswordRequestDTO req) {
        if (req == null || req.getNewPassword() == null || req.getNewPassword().trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入新密码");
        }
        if (!req.getNewPassword().equals(req.getConfirmPassword())) {
            throw new BusinessException("A0400", "两次输入的新密码不一致");
        }
        SysUser user = getUserByIdentifier(username);
        if (user == null) {
            throw new BusinessException("A0404", "用户不存在或登录已失效");
        }

        String oldPwd = req.getOldPassword();
        try { oldPwd = SmUtils.sm2Decrypt(oldPwd); } catch (Exception ignored) {}

        String newPwd = req.getNewPassword();
        try { newPwd = SmUtils.sm2Decrypt(newPwd); } catch (Exception ignored) {}

        if (newPwd.length() < 6) {
            throw new BusinessException("A0400", "新密码长度不能少于 6 位");
        }

        boolean matched = false;
        String bcryptCandidate = isBcryptHash(user.getPasswordHash())
                ? user.getPasswordHash()
                : (isBcryptHash(user.getPasswordCipher()) ? user.getPasswordCipher() : null);
        if (bcryptCandidate != null) {
            try {
                matched = passwordEncoder.matches(oldPwd, bcryptCandidate);
            } catch (Exception ex) {
                log.warn("BCrypt old password check failed for user {}: {}", user.getUsername(), ex.getMessage());
            }
        }
        if (!matched && user.getPasswordCipher() != null && !user.getPasswordCipher().isEmpty()
                && !isBcryptHash(user.getPasswordCipher())) {
            matched = SmUtils.sm3Matches(oldPwd, user.getPasswordCipher());
        }

        if (!matched) {
            throw new BusinessException("A0400", "原登录密码校验错误，请重新输入");
        }

        String newBcryptHash = passwordEncoder.encode(newPwd);
        user.setPasswordHash(newBcryptHash);
        user.setPasswordCipher(newBcryptHash);
        sysUserMapper.updateById(user);
        syncUserToFwptAuth(user, newBcryptHash);
        revokeUserSessionsEverywhere(user);
    }

    public List<SysUserDTO> listUsers(String keyword) {
        QueryWrapper<SysUser> qw = new QueryWrapper<>();
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            qw.and(w -> w.like("username", kw)
                    .or().like("real_name", kw)
                    .or().like("phone", kw)
                    .or().like("id_card", kw)
                    .or().like("role", kw)
                    .or().like("department", kw)
                    .or().like("job_no", kw)
                    .or().like("resource_group", kw));
        }
        qw.orderByDesc("id").last("LIMIT 500");
        List<SysUser> users = sysUserMapper.selectList(qw);
        return userDisplayNameService.formatUserList(users);
    }

    public PageResultDTO<SysUserDTO> pageUsers(int page, int size, String keyword, String role, Integer status) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size > 0 ? size : 10, MAX_PAGE_SIZE));

        QueryWrapper<SysUser> qw = new QueryWrapper<>();
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            String roleAlias = mapRoleAlias(kw);
            qw.and(w -> {
                w.like("username", kw)
                        .or().like("real_name", kw)
                        .or().like("phone", kw)
                        .or().like("id_card", kw)
                        .or().like("role", kw)
                        .or().like("department", kw)
                        .or().like("job_no", kw)
                        .or().like("resource_group", kw);
                if (roleAlias != null && !roleAlias.isEmpty()) {
                    w.or().like("role", roleAlias);
                }
            });
        }
        if (role != null && !role.trim().isEmpty()) {
            String r = role.trim();
            String roleAlias = mapRoleAlias(r);
            if (roleAlias != null) {
                qw.and(w -> w.like("role", r).or().like("role", roleAlias));
            } else {
                qw.like("role", r);
            }
        }
        if (status != null) {
            qw.eq("status", status);
        }
        qw.orderByDesc("id");

        com.baomidou.mybatisplus.extension.plugins.pagination.Page<SysUser> mpPage =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(safePage, safeSize);
        sysUserMapper.selectPage(mpPage, qw);

        List<SysUserDTO> dtos = userDisplayNameService.formatUserList(mpPage.getRecords());
        return PageResultDTO.of(dtos, mpPage.getTotal(), mpPage.getCurrent(), mpPage.getSize());
    }

    private String mapRoleAlias(String kw) {
        if (kw == null) return null;
        String lower = kw.toLowerCase().trim();
        if (lower.contains("研发") || lower.contains("开发人员") || lower.contains("工程师") || lower.contains("研发工程师")) return "DEV";
        if (lower.contains("组长") || lower.contains("主管") || lower.contains("dev_lead")) return "DEV_LEAD";
        if (lower.contains("管理员") || lower.contains("超管") || lower.contains("admin")) return "ADMIN";
        if (lower.contains("dba") || lower.contains("数据库管理员") || lower.contains("架构师")) return "DBA";
        if (lower.contains("审计") || lower.contains("合规") || lower.contains("auditor")) return "AUDITOR";
        if (lower.contains("运维") || lower.contains("ops")) return "OPS";
        if (lower.contains("安全") || lower.contains("cso") || lower.contains("security")) return "SECURITY";
        return null;
    }

    public void saveUser(SysUser user) {
        if (user.getUsername() == null || user.getUsername().trim().isEmpty()) {
            throw new BusinessException("A0400", "用户名不能为空");
        }
        if (user.getTenantId() == null || user.getTenantId().isEmpty()) {
            user.setTenantId("1");
        }
        if (user.getStatus() == null) {
            user.setStatus(1);
        }
        if (user.getRole() == null || user.getRole().isEmpty()) {
            user.setRole("DEV");
        }

        if (user.getPasswordCipher() != null && !user.getPasswordCipher().trim().isEmpty()) {
            String rawPwd = user.getPasswordCipher().trim();
            try { rawPwd = SmUtils.sm2Decrypt(rawPwd); } catch (Exception ignored) {}
            String hash = passwordEncoder.encode(rawPwd);
            user.setPasswordHash(hash);
            user.setPasswordCipher(hash);
        }

        if (user.getId() == null) {
            Long existCount = sysUserMapper.selectCount(new QueryWrapper<SysUser>()
                    .eq("username", user.getUsername().trim())
                    .or(user.getIdCard() != null && !user.getIdCard().trim().isEmpty(), qw -> qw.eq("id_card", user.getIdCard().trim()))
                    .or(user.getPhone() != null && !user.getPhone().trim().isEmpty(), qw -> qw.eq("phone", user.getPhone().trim())));
            if (existCount != null && existCount > 0) {
                throw new BusinessException("A0400", "用户名、手机号或身份证号已存在");
            }
            if (user.getPasswordCipher() == null || user.getPasswordCipher().isEmpty()) {
                String randomHash = passwordEncoder.encode(UUID.randomUUID().toString());
                user.setPasswordHash(randomHash);
                user.setPasswordCipher(randomHash);
            }
            sysUserMapper.insert(user);
        } else {
            if (user.getPasswordCipher() == null || user.getPasswordCipher().isEmpty()) {
                SysUser old = sysUserMapper.selectById(user.getId());
                if (old != null) {
                    user.setPasswordCipher(old.getPasswordCipher());
                    user.setPasswordHash(old.getPasswordHash());
                }
            }
            sysUserMapper.updateById(user);
        }
    }

    public void deleteUser(Long id) {
        SysUser user = id != null ? sysUserMapper.selectById(id) : null;
        if (user != null) {
            revokeUserSessionsEverywhere(user);
        }
        sysUserMapper.deleteById(id);
        disableUserInFwptAuth(id);
    }

    public void toggleStatus(Long id) {
        SysUser user = sysUserMapper.selectById(id);
        if (user != null) {
            int nextStatus = user.getStatus() != null && user.getStatus() == 1 ? 0 : 1;
            user.setStatus(nextStatus);
            sysUserMapper.updateById(user);
            syncUserToFwptAuth(user, null);
            if (nextStatus == 0) {
                revokeUserSessionsEverywhere(user);
            }
        }
    }

    public void resetPassword(Long id, String newPassword) {
        SysUser user = sysUserMapper.selectById(id);
        if (user != null) {
            if (newPassword == null || newPassword.trim().isEmpty()) {
                throw new BusinessException("A0400", "重置密码不能为空");
            }
            String pwd = newPassword.trim();
            try { pwd = SmUtils.sm2Decrypt(pwd); } catch (Exception ignored) {}
            if (pwd.length() < 6) {
                throw new BusinessException("A0400", "新密码长度不能少于 6 位");
            }
            String bcryptHash = passwordEncoder.encode(pwd);
            user.setPasswordHash(bcryptHash);
            user.setPasswordCipher(bcryptHash);
            sysUserMapper.updateById(user);
            syncUserToFwptAuth(user, bcryptHash);
            revokeUserSessionsEverywhere(user);
        }
    }
}
