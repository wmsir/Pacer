package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.QrLoginDTO;
import com.wmdb.model.SysUser;
import com.wmdb.model.SysUserDTO;
import com.wmdb.security.DevProfileSafetyGuard;
import com.wmdb.security.JwtUtils;
import com.wmdb.utils.BoundedTtlCache;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 国内主流 APP 扫码登录业务服务（有界 TTL 缓存 + canonical username JWT）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QrLoginService {

    private static final long QR_TTL_MILLIS = TimeUnit.MINUTES.toMillis(3);

    private final SysUserMapper sysUserMapper;
    private final UserDisplayNameService userDisplayNameService;
    private final JwtUtils jwtUtils;

    @Value("${spring.profiles.active:prod}")
    private String activeProfile;

    @Autowired(required = false)
    private DevProfileSafetyGuard devProfileSafetyGuard;

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    private static final String REDIS_QR_PREFIX = "pacer:qr:session:";

    private boolean isDevEnvironment() {
        if (activeProfile == null) return false;
        return Arrays.stream(activeProfile.split(","))
                .map(String::trim)
                .anyMatch(p -> "dev".equalsIgnoreCase(p) || "local".equalsIgnoreCase(p));
    }

    private boolean isDevShortcutAllowed(HttpServletRequest request) {
        if (devProfileSafetyGuard != null) {
            return devProfileSafetyGuard.isDevShortcutAllowed(request);
        }
        return isDevEnvironment() && DevProfileSafetyGuard.isLoopbackRequest(request);
    }

    private final BoundedTtlCache<String, QrSession> qrCache = new BoundedTtlCache<>(10_000, QR_TTL_MILLIS);

    private void saveSession(QrSession session) {
        if (session == null || session.qrKey == null) return;
        long remainMs = Math.max(1000L, session.expireTime - System.currentTimeMillis());
        qrCache.put(session.qrKey, session, remainMs);
        if (stringRedisTemplate != null && objectMapper != null) {
            try {
                stringRedisTemplate.opsForValue().set(
                        REDIS_QR_PREFIX + session.qrKey,
                        objectMapper.writeValueAsString(session),
                        Duration.ofMillis(remainMs));
            } catch (Exception e) {
                log.debug("[QrLogin] Redis 写入扫码会话不可用，已回退本地缓存: {}", e.getMessage());
            }
        }
    }

    private QrSession loadSession(String qrKey) {
        if (qrKey == null || qrKey.isBlank()) return null;
        if (stringRedisTemplate != null && objectMapper != null) {
            try {
                String json = stringRedisTemplate.opsForValue().get(REDIS_QR_PREFIX + qrKey);
                if (json != null && !json.isBlank()) {
                    return objectMapper.readValue(json, QrSession.class);
                }
            } catch (Exception e) {
                log.debug("[QrLogin] Redis 读取扫码会话不可用，已回退本地缓存: {}", e.getMessage());
            }
        }
        return qrCache.get(qrKey);
    }

    @Data
    public static class QrSession {
        String qrKey;
        String channel;
        String channelName;
        String status;
        String statusMsg;
        long createTime;
        long expireTime;
        String token;
        SysUserDTO user;
    }

    public QrLoginDTO generateQr(String channel) {
        if (channel == null || channel.trim().isEmpty()) {
            channel = "WECOM";
        }
        channel = channel.toUpperCase().trim();

        String channelName = switch (channel) {
            case "WECOM" -> "企业微信";
            case "DINGTALK" -> "钉钉";
            case "FEISHU" -> "飞书";
            case "SSO" -> "统一单点登录 (SSO)";
            default -> "主流移动办公 APP";
        };

        String qrKey = "QR_" + UUID.randomUUID().toString().replace("-", "");
        long now = System.currentTimeMillis();
        long expireAt = now + QR_TTL_MILLIS;

        QrSession session = new QrSession();
        session.qrKey = qrKey;
        session.channel = channel;
        session.channelName = channelName;
        session.status = "WAITING";
        session.statusMsg = "请使用 " + channelName + " 扫描二维码登录";
        session.createTime = now;
        session.expireTime = expireAt;

        saveSession(session);

        String qrUrl = switch (channel) {
            case "WECOM" -> "https://open.work.weixin.qq.com/wwopen/sso/qrConnect?appid=ww_demo_enterprise&agentid=1000002&redirect_uri=http%3A%2F%2Fwmdb.local%2Fqr%2Fcallback&state=" + qrKey;
            case "DINGTALK" -> "https://login.dingtalk.com/oauth2/auth?redirect_uri=http%3A%2F%2Fwmdb.local%2Fqr%2Fcallback&response_type=code&client_id=ding_demo_app&scope=openid&state=" + qrKey;
            case "FEISHU" -> "https://passport.feishu.cn/suite/pas/oauth/authorize?app_id=cli_demo_feishu&redirect_uri=http%3A%2F%2Fwmdb.local%2Fqr%2Fcallback&response_type=code&state=" + qrKey;
            default -> "http://wmdb.local/sso/login?client_id=wmdb_sso&state=" + qrKey;
        };

        return QrLoginDTO.builder()
                .qrKey(qrKey)
                .channel(channel)
                .channelName(channelName)
                .qrUrl(qrUrl)
                .qrContent(qrUrl)
                .status("WAITING")
                .statusMsg("请使用 " + channelName + " 扫描二维码登录")
                .expireSeconds(180L)
                .build();
    }

    public QrLoginDTO checkStatus(String qrKey) {
        QrSession session = loadSession(qrKey);
        if (session == null) {
            return QrLoginDTO.builder()
                    .qrKey(qrKey)
                    .status("EXPIRED")
                    .statusMsg("二维码已失效，请点击刷新")
                    .expireSeconds(0L)
                    .build();
        }

        long now = System.currentTimeMillis();
        if (now > session.expireTime) {
            session.status = "EXPIRED";
            session.statusMsg = "二维码已过期，请刷新重新获取";
        }

        long remainSeconds = Math.max(0, (session.expireTime - now) / 1000);

        return QrLoginDTO.builder()
                .qrKey(session.qrKey)
                .channel(session.channel)
                .channelName(session.channelName)
                .status(session.status)
                .statusMsg(session.statusMsg)
                .expireSeconds(remainSeconds)
                .token(session.token)
                .user(session.user)
                .build();
    }

    /**
     * 模拟移动端扫码与确认授权（B18：仅限 dev/local 开发测试环境且来源必须为本机回环地址）
     */
    public QrLoginDTO mockScanAndConfirm(String qrKey, String account) {
        return mockScanAndConfirm(qrKey, account, null);
    }

    public QrLoginDTO mockScanAndConfirm(String qrKey, String account, HttpServletRequest request) {
        if (!isDevShortcutAllowed(request)) {
            throw new BusinessException("A0301", "生产环境或非本机来源已禁用模拟扫码授权");
        }
        QrSession session = loadSession(qrKey);
        if (session == null) {
            throw new BusinessException("A0400", "二维码已过期或不存在");
        }
        if (System.currentTimeMillis() > session.expireTime) {
            session.status = "EXPIRED";
            session.statusMsg = "二维码已过期，请刷新";
            throw new BusinessException("A0400", "二维码已过期，请刷新");
        }
        if (account == null || account.trim().isEmpty()) {
            throw new BusinessException("A0400", "请显式指定用于本地模拟登录的用户名");
        }

        String username = account.trim();
        SysUser user = sysUserMapper.selectOne(new QueryWrapper<SysUser>()
                .eq("username", username)
                .last("LIMIT 1"));
        if (user == null) {
            throw new BusinessException("A0404", "未找到指定用户：" + username);
        }
        if (user.getStatus() != null && user.getStatus() == 0) {
            throw new BusinessException("A0301", "账号已被冻结禁用");
        }

        String canonicalUsername = user.getUsername().trim();
        String realName = user.getRealName() != null ? user.getRealName() : canonicalUsername;
        String token = jwtUtils.generateToken(canonicalUsername, realName);
        String displayName = userDisplayNameService.getDisplayName(user);

        SysUserDTO userDTO = SysUserDTO.builder()
                .id(user.getId())
                .tenantId(user.getTenantId())
                .username(canonicalUsername)
                .realName(user.getRealName())
                .displayName(displayName)
                .role(user.getRole())
                .resourceGroup(user.getResourceGroup())
                .status(user.getStatus())
                .build();

        session.status = "CONFIRMED";
        session.statusMsg = session.channelName + " 扫码授权成功，正在进入系统...";
        session.token = token;
        session.user = userDTO;
        saveSession(session);

        log.info("QR Login Confirmed via {}: user={}", session.channel, canonicalUsername);
        return checkStatus(qrKey);
    }

    public String handleOAuthCallback(String channel, String authCode, String stateQrKey) {
        if (!isDevEnvironment()) {
            throw new BusinessException("A0301", "生产环境尚未启用开放平台回调登录，请使用统一认证通道");
        }
        log.info("Received OAuth Callback from {}: state={}", channel, stateQrKey);
        return "开放平台回调需在 dev 环境通过 /mock-confirm 指定测试用户名完成授权";
    }
}
