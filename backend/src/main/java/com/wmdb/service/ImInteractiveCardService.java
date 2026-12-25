package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.NotificationConfigDTO;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SqlTicketDetail;
import com.wmdb.model.SysUser;
import com.wmdb.utils.BoundedTtlCache;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;

/**
 * 即时通讯互动审批卡片构建、签名验签与高优先级带外告警服务
 * <p>
 * 1. 构建钉钉 ActionCard、飞书互动卡片、企业微信模板卡片载荷，包含风险等级、预估影响行数、SQL 摘要预览（<= 300 字符）
 *    与 HMAC-SHA256 签名审批/驳回回调参数；
 * 2. 回调处理强制校验 HMAC 签名（常量时间比对）、5 分钟时间戳有效期与一次性 Nonce 防重放；
 * 3. 低/中危工单可直接从即时通讯完成审批或驳回并触发实时推送更新；高危/严重工单严禁直接快捷审批，返回控制台二次 MFA 核验直达链接；
 * 4. 提供高优先级全局告警广播与定向带外私密消息投递（企微直推 / 邮件）。
 * </p>
 */
@Slf4j
@Service
public class ImInteractiveCardService {

    public static final int MAX_SQL_PREVIEW_CHARS = 300;
    public static final long CALLBACK_WINDOW_SECONDS = 300L;
    private static final long NONCE_TTL_MILLIS = 600_000L;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Set<String> SUPPORTED_PROVIDERS = Set.of("dingtalk", "feishu", "wecom", "wechat");
    private static final Set<String> HIGH_RISK_LEVELS = Set.of("HIGH", "CRITICAL", "P0", "P1");
    private static final Set<String> APPROVER_ROLES = Set.of("ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD", "AUDITOR");

    private final BoundedTtlCache<String, Boolean> usedNonces = new BoundedTtlCache<>(50_000, NONCE_TTL_MILLIS);

    private final SqlTicketMapper sqlTicketMapper;
    private final SysUserMapper sysUserMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final TicketService ticketService;

    @Autowired(required = false)
    private NotificationConfigService notificationConfigService;

    @Lazy
    @Autowired(required = false)
    private NotificationService notificationService;

    @Autowired(required = false)
    private EmailService emailService;

    @Autowired(required = false)
    private BrandingService brandingService;

    @Autowired(required = false)
    private UserDisplayNameService userDisplayNameService;

    @Autowired(required = false)
    private RealtimeEventBus realtimeEventBus;

    @Value("${wmdb.im.callback-secret:}")
    private String configuredCallbackSecret = "";

    @Value("${wmdb.jwt.secret:}")
    private String fallbackJwtSecret = "";

    @Value("${pacer.public-base-url:}")
    private String publicBaseUrl = "";

    public ImInteractiveCardService(SqlTicketMapper sqlTicketMapper,
                                    SysUserMapper sysUserMapper,
                                    DbInstanceMapper dbInstanceMapper,
                                    @Lazy TicketService ticketService) {
        this.sqlTicketMapper = sqlTicketMapper;
        this.sysUserMapper = sysUserMapper;
        this.dbInstanceMapper = dbInstanceMapper;
        this.ticketService = ticketService;
    }

    // 便于单元测试按需注入可选依赖
    public void setConfiguredCallbackSecret(String secret) {
        this.configuredCallbackSecret = secret != null ? secret : "";
    }

    public void setPublicBaseUrl(String baseUrl) {
        this.publicBaseUrl = baseUrl != null ? baseUrl : "";
    }

    public void setRealtimeEventBus(RealtimeEventBus realtimeEventBus) {
        this.realtimeEventBus = realtimeEventBus;
    }

    public void setNotificationConfigService(NotificationConfigService notificationConfigService) {
        this.notificationConfigService = notificationConfigService;
    }

    public void setNotificationService(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    public void setEmailService(EmailService emailService) {
        this.emailService = emailService;
    }

    public void setUserDisplayNameService(UserDisplayNameService userDisplayNameService) {
        this.userDisplayNameService = userDisplayNameService;
    }

    // =========================================================================
    // HMAC-SHA256 回调签名与常量时间验签
    // =========================================================================

    public static String signCallbackPayload(String provider, Long ticketId, String action,
                                             long timestampSec, String nonce, String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("签名密钥不能为空");
        }
        String canonical = canonicalizeCallback(provider, ticketId, action, timestampSec, nonce);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.trim().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 签名计算失败", e);
        }
    }

    public static boolean verifyCallbackSignature(String provider, Long ticketId, String action,
                                                  long timestampSec, String nonce, String secret,
                                                  String providedSignature) {
        if (provider == null || provider.isBlank()
                || ticketId == null
                || action == null || action.isBlank()
                || nonce == null || nonce.isBlank()
                || secret == null || secret.isBlank()
                || providedSignature == null || providedSignature.isBlank()) {
            return false;
        }
        try {
            String expected = signCallbackPayload(provider, ticketId, action, timestampSec, nonce, secret);
            byte[] expectedBytes = expected.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
            byte[] providedBytes = providedSignature.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
            return MessageDigest.isEqual(expectedBytes, providedBytes);
        } catch (Exception e) {
            return false;
        }
    }

    private static String canonicalizeCallback(String provider, Long ticketId, String action,
                                               long timestampSec, String nonce) {
        return normalizeProvider(provider) + "|"
                + (ticketId != null ? ticketId : "") + "|"
                + (action != null ? action.trim().toUpperCase(Locale.ROOT) : "") + "|"
                + timestampSec + "|"
                + (nonce != null ? nonce.trim() : "");
    }

    // =========================================================================
    // 钉钉 / 飞书 / 企业微信 审批卡片载荷构造
    // =========================================================================

    public Map<String, Object> buildDingtalkActionCard(SqlTicket ticket, SqlTicketDetail detail) {
        return buildDingtalkActionCard(ticket, detail, resolveCallbackBaseUrl(), resolveCallbackSecret("dingtalk"));
    }

    public Map<String, Object> buildDingtalkActionCard(SqlTicket ticket, SqlTicketDetail detail,
                                                       String callbackBaseUrl, String secret) {
        CardMetadata meta = extractCardMetadata(ticket, detail);
        long nowSec = Instant.now().getEpochSecond();
        String approveUrl = buildSignedCallbackUrl(callbackBaseUrl, "dingtalk", meta.ticketId, "APPROVE", nowSec, generateNonce(), secret);
        String rejectUrl = buildSignedCallbackUrl(callbackBaseUrl, "dingtalk", meta.ticketId, "REJECT", nowSec, generateNonce(), secret);
        String detailUrl = buildTicketDeepLink(meta.ticketId, meta.highRisk);

        StringBuilder md = new StringBuilder();
        md.append("### ").append(meta.title).append("\n\n");
        md.append("- **工单编号**：#").append(meta.ticketId).append("\n");
        md.append("- **目标数据库**：").append(meta.dbName).append("\n");
        md.append("- **申请人**：").append(meta.applicant).append("\n");
        md.append("- **风险等级**：**").append(meta.riskLevel).append("**\n");
        md.append("- **预估影响行数**：").append(meta.estimatedRows).append(" 行\n");
        if (meta.highRisk) {
            md.append("- **安全提示**：高危变更禁止快捷审批，请前往控制台完成二次 MFA 核验\n");
        }
        md.append("\n**SQL 摘要预览**：\n```sql\n").append(meta.sqlPreview).append("\n```\n");

        List<Map<String, Object>> btns = new ArrayList<>();
        btns.add(Map.of("title", meta.highRisk ? "前往二次核验通过" : "通过审批", "actionURL", approveUrl));
        btns.add(Map.of("title", "驳回工单", "actionURL", rejectUrl));
        btns.add(Map.of("title", "查看工单详情", "actionURL", detailUrl));

        Map<String, Object> actionCard = new LinkedHashMap<>();
        actionCard.put("title", meta.title);
        actionCard.put("text", md.toString());
        actionCard.put("btnOrientation", "1");
        actionCard.put("btns", btns);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("msgtype", "actionCard");
        payload.put("actionCard", actionCard);
        return payload;
    }

    public Map<String, Object> buildFeishuInteractiveCard(SqlTicket ticket, SqlTicketDetail detail) {
        return buildFeishuInteractiveCard(ticket, detail, resolveCallbackBaseUrl(), resolveCallbackSecret("feishu"));
    }

    public Map<String, Object> buildFeishuInteractiveCard(SqlTicket ticket, SqlTicketDetail detail,
                                                          String callbackBaseUrl, String secret) {
        CardMetadata meta = extractCardMetadata(ticket, detail);
        long nowSec = Instant.now().getEpochSecond();

        String approveNonce = generateNonce();
        String approveSig = signCallbackPayload("feishu", meta.ticketId, "APPROVE", nowSec, approveNonce, secret);
        String approveUrl = formatCallbackUrl(callbackBaseUrl, "feishu", meta.ticketId, "APPROVE", nowSec, approveNonce, approveSig);

        String rejectNonce = generateNonce();
        String rejectSig = signCallbackPayload("feishu", meta.ticketId, "REJECT", nowSec, rejectNonce, secret);
        String rejectUrl = formatCallbackUrl(callbackBaseUrl, "feishu", meta.ticketId, "REJECT", nowSec, rejectNonce, rejectSig);

        String detailUrl = buildTicketDeepLink(meta.ticketId, meta.highRisk);

        StringBuilder md = new StringBuilder();
        md.append("**工单编号**：#").append(meta.ticketId).append("\n");
        md.append("**目标数据库**：").append(meta.dbName).append("\n");
        md.append("**申请人**：").append(meta.applicant).append("\n");
        md.append("**风险等级**：").append(meta.riskLevel).append("  |  **预估影响行数**：").append(meta.estimatedRows).append(" 行\n");
        if (meta.highRisk) {
            md.append("**安全要求**：该工单为高危变更，需在控制台完成二次 MFA 核验后审批。\n");
        }
        md.append("**SQL 摘要预览**：\n`").append(meta.sqlPreview).append("`");

        Map<String, Object> approveValue = new LinkedHashMap<>();
        approveValue.put("provider", "feishu");
        approveValue.put("ticketId", String.valueOf(meta.ticketId));
        approveValue.put("action", "APPROVE");
        approveValue.put("timestamp", nowSec);
        approveValue.put("nonce", approveNonce);
        approveValue.put("signature", approveSig);
        approveValue.put("callbackUrl", approveUrl);

        Map<String, Object> rejectValue = new LinkedHashMap<>();
        rejectValue.put("provider", "feishu");
        rejectValue.put("ticketId", String.valueOf(meta.ticketId));
        rejectValue.put("action", "REJECT");
        rejectValue.put("timestamp", nowSec);
        rejectValue.put("nonce", rejectNonce);
        rejectValue.put("signature", rejectSig);
        rejectValue.put("callbackUrl", rejectUrl);

        Map<String, Object> approveBtn = new LinkedHashMap<>();
        approveBtn.put("tag", "button");
        approveBtn.put("type", "primary");
        approveBtn.put("text", Map.of("tag", "plain_text", "content", meta.highRisk ? "控制台二次核验审批" : "通过审批"));
        approveBtn.put("value", approveValue);

        Map<String, Object> rejectBtn = new LinkedHashMap<>();
        rejectBtn.put("tag", "button");
        rejectBtn.put("type", "danger");
        rejectBtn.put("text", Map.of("tag", "plain_text", "content", "驳回工单"));
        rejectBtn.put("value", rejectValue);

        Map<String, Object> detailBtn = new LinkedHashMap<>();
        detailBtn.put("tag", "button");
        detailBtn.put("type", "default");
        detailBtn.put("text", Map.of("tag", "plain_text", "content", "查看详情"));
        detailBtn.put("url", detailUrl);

        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(Map.of("tag", "markdown", "content", md.toString()));
        elements.add(Map.of("tag", "action", "actions", List.of(approveBtn, rejectBtn, detailBtn)));

        Map<String, Object> card = new LinkedHashMap<>();
        card.put("config", Map.of("wide_screen_mode", true));
        card.put("header", Map.of(
                "title", Map.of("tag", "plain_text", "content", meta.title),
                "template", meta.highRisk ? "red" : "blue"
        ));
        card.put("elements", elements);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("msg_type", "interactive");
        payload.put("card", card);
        return payload;
    }

    public Map<String, Object> buildWecomTemplateCard(SqlTicket ticket, SqlTicketDetail detail) {
        return buildWecomTemplateCard(ticket, detail, resolveCallbackBaseUrl(), resolveCallbackSecret("wecom"));
    }

    public Map<String, Object> buildWecomTemplateCard(SqlTicket ticket, SqlTicketDetail detail,
                                                      String callbackBaseUrl, String secret) {
        CardMetadata meta = extractCardMetadata(ticket, detail);
        long nowSec = Instant.now().getEpochSecond();

        String approveNonce = generateNonce();
        String approveSig = signCallbackPayload("wecom", meta.ticketId, "APPROVE", nowSec, approveNonce, secret);
        String approveUrl = formatCallbackUrl(callbackBaseUrl, "wecom", meta.ticketId, "APPROVE", nowSec, approveNonce, approveSig);

        String rejectNonce = generateNonce();
        String rejectSig = signCallbackPayload("wecom", meta.ticketId, "REJECT", nowSec, rejectNonce, secret);
        String rejectUrl = formatCallbackUrl(callbackBaseUrl, "wecom", meta.ticketId, "REJECT", nowSec, rejectNonce, rejectSig);

        String detailUrl = buildTicketDeepLink(meta.ticketId, meta.highRisk);

        List<Map<String, Object>> horizontalList = List.of(
                Map.of("keyname", "工单编号", "value", "#" + meta.ticketId),
                Map.of("keyname", "风险等级", "value", meta.riskLevel),
                Map.of("keyname", "预估影响行数", "value", meta.estimatedRows + " 行"),
                Map.of("keyname", "目标数据库", "value", meta.dbName),
                Map.of("keyname", "申请人", "value", meta.applicant)
        );

        Map<String, Object> approveButton = new LinkedHashMap<>();
        approveButton.put("text", meta.highRisk ? "二次核验通过" : "通过审批");
        approveButton.put("style", 1);
        approveButton.put("key", "APPROVE:" + meta.ticketId + ":" + nowSec + ":" + approveNonce + ":" + approveSig);
        approveButton.put("url", approveUrl);

        Map<String, Object> rejectButton = new LinkedHashMap<>();
        rejectButton.put("text", "驳回工单");
        rejectButton.put("style", 3);
        rejectButton.put("key", "REJECT:" + meta.ticketId + ":" + nowSec + ":" + rejectNonce + ":" + rejectSig);
        rejectButton.put("url", rejectUrl);

        Map<String, Object> templateCard = new LinkedHashMap<>();
        templateCard.put("card_type", "button_interaction");
        templateCard.put("main_title", Map.of(
                "title", meta.title,
                "desc", meta.highRisk ? "高危变更需前往控制台完成二次 MFA 核验" : "点击下方按钮快捷处理审批"
        ));
        templateCard.put("horizontal_content_list", horizontalList);
        templateCard.put("quote_area", Map.of(
                "type", 0,
                "title", "SQL 摘要预览",
                "quote_text", meta.sqlPreview
        ));
        templateCard.put("button_list", List.of(approveButton, rejectButton));
        templateCard.put("card_action", Map.of("type", 1, "url", detailUrl));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("msgtype", "template_card");
        payload.put("template_card", templateCard);
        return payload;
    }

    // =========================================================================
    // IM 快捷审批回调处理（签名 + 5 分钟时间窗 + Nonce 防重放 + 高危 MFA 强拦）
    // =========================================================================

    public ImCallbackResponse handleInteractiveCallback(String provider, ImCallbackRequest request) {
        return handleInteractiveCallback(provider, request, null);
    }

    public ImCallbackResponse handleInteractiveCallback(String provider, ImCallbackRequest request, String secretOverride) {
        String normProvider = normalizeProvider(provider);
        if (!SUPPORTED_PROVIDERS.contains(normProvider)) {
            throw new BusinessException("A0400", "不支持的协同回调渠道：" + provider);
        }
        if (request == null || request.getTicketId() == null) {
            throw new BusinessException("A0400", "回调参数缺少工单编号");
        }
        String normAction = request.getAction() != null ? request.getAction().trim().toUpperCase(Locale.ROOT) : "";
        if (!"APPROVE".equals(normAction) && !"REJECT".equals(normAction)) {
            throw new BusinessException("A0400", "不支持的审批动作，仅支持 APPROVE 或 REJECT");
        }
        if (request.getTimestamp() == null) {
            throw new BusinessException("A0403", "回调请求缺少时间戳参数");
        }
        if (!StringUtils.hasText(request.getNonce()) || !StringUtils.hasText(request.getSignature())) {
            throw new BusinessException("A0403", "回调请求缺少防重放随机串或安全签名");
        }

        // 1. 5 分钟时间戳有效期校验
        long nowSec = Instant.now().getEpochSecond();
        if (Math.abs(nowSec - request.getTimestamp()) > CALLBACK_WINDOW_SECONDS) {
            throw new BusinessException("A0403", "审批回调请求已超过 5 分钟有效期，请刷新消息卡片或前往控制台操作");
        }

        // 2. HMAC-SHA256 常量时间验签
        String secret = StringUtils.hasText(secretOverride) ? secretOverride.trim() : resolveCallbackSecret(normProvider);
        if (!StringUtils.hasText(secret)) {
            throw new BusinessException("A0403", "系统未配置该渠道的回调签名密钥，拒绝处理快捷审批");
        }
        boolean sigOk = verifyCallbackSignature(
                normProvider,
                request.getTicketId(),
                normAction,
                request.getTimestamp(),
                request.getNonce(),
                secret,
                request.getSignature()
        );
        if (!sigOk) {
            throw new BusinessException("A0403", "审批回调签名校验失败，请求已被安全拦截");
        }

        // 3. Nonce 一次性防重放保护（校验通过后立即登记）
        String replayKey = normProvider + ":" + request.getTicketId() + ":" + normAction + ":" + request.getNonce().trim();
        if (!usedNonces.putIfAbsent(replayKey, Boolean.TRUE, NONCE_TTL_MILLIS)) {
            throw new BusinessException("A0403", "检测到重放请求，该审批卡片链接已使用或失效");
        }

        // 4. 将 IM 账号解析为平台用户并校验审批角色
        SysUser actor = resolveImActor(request.getActorId());
        if (actor == null) {
            throw new BusinessException("A0403", "未找到与该协同账号绑定的平台用户，请先在个人设置中绑定协同账号");
        }
        if (actor.getStatus() != null && actor.getStatus() == 0) {
            throw new BusinessException("A0403", "当前审批人账号已被禁用");
        }
        if (!hasApproverRole(actor)) {
            throw new BusinessException("A0301", "当前账号无工单审批权限");
        }

        // 5. 加载工单并执行风险分级管控
        SqlTicket ticket = sqlTicketMapper.selectById(request.getTicketId());
        if (ticket == null) {
            throw new BusinessException("A0404", "目标工单不存在: #" + request.getTicketId());
        }

        boolean highRisk = isHighRiskTicket(ticket);
        String riskLabel = normalizeRiskLevel(ticket.getRiskLevel(), highRisk);
        String deepLink = buildTicketDeepLink(ticket.getId(), highRisk);

        if ("APPROVE".equals(normAction) && highRisk) {
            log.warn("[IM回调] 高危工单 #{} (risk={}) 拒绝直接快捷审批，要求前往控制台二次 MFA 核验: actor={}",
                    ticket.getId(), riskLabel, actor.getUsername());
            return ImCallbackResponse.builder()
                    .success(false)
                    .requiresWebMfa(true)
                    .ticketId(String.valueOf(ticket.getId()))
                    .action(normAction)
                    .riskLevel(riskLabel)
                    .operator(actor.getUsername())
                    .deepLinkUrl(deepLink)
                    .message("高危工单禁止在即时通讯卡片中直接审批，请打开安全链接在控制台完成二次 MFA 核验后再审批")
                    .build();
        }

        String comment = StringUtils.hasText(request.getComment())
                ? request.getComment().trim()
                : ("APPROVE".equals(normAction) ? "通过协同互动卡片审批通过" : "通过协同互动卡片驳回");

        if ("APPROVE".equals(normAction)) {
            ticketService.approveTicket(ticket.getId(), actor.getUsername(), comment);
        } else {
            ticketService.rejectTicket(ticket.getId(), actor.getUsername(), comment);
        }

        // 推送实时待办与工单操作事件
        if (realtimeEventBus != null) {
            realtimeEventBus.publishPendingApprovalsChanged(null);
            Map<String, Object> logPayload = new LinkedHashMap<>();
            logPayload.put("ticketId", String.valueOf(ticket.getId()));
            logPayload.put("operationType", "APPROVE".equals(normAction) ? "IM_APPROVE" : "IM_REJECT");
            logPayload.put("operatorName", resolveDisplayName(actor));
            logPayload.put("comment", comment);
            logPayload.put("provider", normProvider);
            realtimeEventBus.publishTicketLog(ticket.getId(), logPayload);
        }

        return ImCallbackResponse.builder()
                .success(true)
                .requiresWebMfa(false)
                .ticketId(String.valueOf(ticket.getId()))
                .action(normAction)
                .riskLevel(riskLabel)
                .operator(actor.getUsername())
                .deepLinkUrl(deepLink)
                .message("APPROVE".equals(normAction) ? "工单审批已通过" : "工单已驳回")
                .build();
    }

    // =========================================================================
    // 高优先级告警广播 & 定向带外私密信息投递
    // =========================================================================

    /**
     * 通过全部已启用的企业通讯通道（钉钉/飞书/企微/通用 Webhook）与实时推送总线广播高优先级安全告警
     */
    public void sendHighPriorityAlert(String title, String markdown) {
        String safeTitle = StringUtils.hasText(title) ? title.trim() : "高优先级安全告警";
        String safeBody = StringUtils.hasText(markdown) ? markdown.trim() : safeTitle;

        if (notificationConfigService != null) {
            try {
                NotificationConfigDTO cfg = notificationConfigService.getRawConfig();
                if (cfg != null) {
                    if (cfg.getDingtalk() != null && Boolean.TRUE.equals(cfg.getDingtalk().getEnabled())) {
                        notificationConfigService.sendDingtalkMessage(safeTitle, safeBody);
                    }
                    if (cfg.getFeishu() != null && Boolean.TRUE.equals(cfg.getFeishu().getEnabled())) {
                        notificationConfigService.sendFeishuMessage(safeTitle, safeBody, "FAILED", null);
                    }
                    if (cfg.getWechat() != null && Boolean.TRUE.equals(cfg.getWechat().getEnabled())
                            && StringUtils.hasText(cfg.getWechat().getWebhookUrl())) {
                        notificationConfigService.sendWecomWebhookMessage("### " + safeTitle + "\n" + safeBody);
                    }
                    if (cfg.getGenericWebhook() != null && Boolean.TRUE.equals(cfg.getGenericWebhook().getEnabled())) {
                        notificationConfigService.sendGenericWebhook("SECURITY_ALERT", safeTitle, safeBody, null);
                    }
                }
            } catch (Exception e) {
                log.warn("[IM高优告警] 广播外部通知通道失败: {}", e.getMessage());
            }
        }

        if (realtimeEventBus != null) {
            realtimeEventBus.publishSecurityAlert(safeTitle, safeBody);
        }
    }

    /**
     * 将一次性私密确认码/口令通过带外私聊或企业邮箱定向投递给指定个人（绝不向公开群组广播）
     *
     * @return 投递成功的通道标识：WECOM_DIRECT / EMAIL / NONE
     */
    public String sendDirectSecretToUser(SysUser user, String title, String content) {
        if (user == null || !StringUtils.hasText(content)) {
            return "NONE";
        }
        String safeTitle = StringUtils.hasText(title) ? title.trim() : "安全一次性校验通知";

        // 1. 优先尝试企业微信点对点直发
        if (notificationService != null) {
            String erp = StringUtils.hasText(user.getWorkWechat()) ? user.getWorkWechat().trim()
                    : (StringUtils.hasText(user.getJobNo()) ? user.getJobNo().trim() : user.getUsername());
            if (StringUtils.hasText(erp)) {
                try {
                    NotificationService.PushResult res = notificationService.sendMessage(erp, "### " + safeTitle + "\n" + content);
                    if (res != null && res.isSuccess()) {
                        return "WECOM_DIRECT";
                    }
                } catch (Exception e) {
                    log.debug("[带外直发] 企微私聊投递失败，尝试邮件通道: {}", e.getMessage());
                }
            }
        }

        // 2. 回退企业邮箱定向发信
        if (emailService != null && emailService.isEmailConfigured()
                && StringUtils.hasText(user.getEmail()) && user.getEmail().contains("@")) {
            try {
                String escaped = content.replace("&", "&amp;")
                        .replace("<", "&lt;")
                        .replace(">", "&gt;")
                        .replace("\n", "<br/>");
                String html = "<div style='font-family:sans-serif;max-width:560px;margin:0 auto;padding:20px;border:1px solid #e2e8f0;border-radius:10px;'>"
                        + "<h3 style='margin-top:0;color:#0f172a;'>" + safeTitle.replace("<", "&lt;") + "</h3>"
                        + "<div style='font-size:14px;color:#334155;line-height:1.7;'>" + escaped + "</div>"
                        + "<p style='color:#64748b;font-size:12px;margin-top:16px;'>此消息仅限收件人本人使用，请勿转发至公共群组。</p>"
                        + "</div>";
                if (emailService.sendHtmlEmail(user.getEmail().trim(), safeTitle, html)) {
                    return "EMAIL";
                }
            } catch (Exception e) {
                log.warn("[带外直发] 邮件投递失败: {}", e.getMessage());
            }
        }

        return "NONE";
    }

    // =========================================================================
    // 内部辅助方法
    // =========================================================================

    public static String truncateSqlPreview(String sqlText, int maxChars) {
        if (sqlText == null || sqlText.isBlank()) {
            return "(无 SQL 内容)";
        }
        int limit = Math.max(16, maxChars);
        String collapsed = sqlText.replaceAll("\\s+", " ").trim();
        if (collapsed.length() <= limit) {
            return collapsed;
        }
        return collapsed.substring(0, limit - 3) + "...";
    }

    public static boolean isHighRiskLevel(String riskLevel) {
        if (riskLevel == null || riskLevel.isBlank()) return false;
        return HIGH_RISK_LEVELS.contains(riskLevel.trim().toUpperCase(Locale.ROOT));
    }

    public boolean isHighRiskTicket(SqlTicket ticket) {
        if (ticket == null) return false;
        if (StringUtils.hasText(ticket.getRiskLevel())) {
            return isHighRiskLevel(ticket.getRiskLevel());
        }
        // 未显式标记 riskLevel 时，对生产环境的 DDL 变更按高危保守处理
        boolean isDdl = "DDL".equalsIgnoreCase(ticket.getType()) || "DDL_CHANGE".equalsIgnoreCase(ticket.getType());
        if (isDdl && ticket.getInstanceId() != null && dbInstanceMapper != null) {
            DbInstance inst = dbInstanceMapper.selectById(ticket.getInstanceId());
            if (inst != null && "PROD".equalsIgnoreCase(inst.getEnv())) {
                return true;
            }
        }
        return false;
    }

    private SysUser resolveImActor(String actorId) {
        if (!StringUtils.hasText(actorId) || sysUserMapper == null) {
            return null;
        }
        String clean = actorId.trim();
        return sysUserMapper.selectOne(new QueryWrapper<SysUser>()
                .and(w -> w.eq("work_wechat", clean)
                        .or().eq("dingtalk", clean)
                        .or().eq("feishu", clean)
                        .or().eq("username", clean))
                .last("LIMIT 1"));
    }

    private boolean hasApproverRole(SysUser user) {
        if (user == null) return false;
        List<String> roles = userDisplayNameService != null
                ? userDisplayNameService.parseRoles(user.getRole())
                : parseRolesFallback(user.getRole());
        for (String role : roles) {
            if (role != null && APPROVER_ROLES.contains(role.trim().toUpperCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static List<String> parseRolesFallback(String raw) {
        if (raw == null || raw.isBlank()) return Collections.emptyList();
        List<String> list = new ArrayList<>();
        for (String token : raw.split("[,\\[\\]\\s\"']+")) {
            if (!token.isBlank()) list.add(token.trim());
        }
        return list;
    }

    private String resolveDisplayName(SysUser user) {
        if (user == null) return "";
        if (StringUtils.hasText(user.getRealName())) return user.getRealName().trim();
        return user.getUsername() != null ? user.getUsername() : "";
    }

    private String resolveCallbackSecret(String provider) {
        if (notificationConfigService != null) {
            try {
                NotificationConfigDTO cfg = notificationConfigService.getRawConfig();
                if (cfg != null) {
                    if ("dingtalk".equals(provider) && cfg.getDingtalk() != null && StringUtils.hasText(cfg.getDingtalk().getSecret())) {
                        return cfg.getDingtalk().getSecret().trim();
                    }
                    if ("feishu".equals(provider) && cfg.getFeishu() != null) {
                        if (StringUtils.hasText(cfg.getFeishu().getSecret())) return cfg.getFeishu().getSecret().trim();
                        if (StringUtils.hasText(cfg.getFeishu().getAppSecret())) return cfg.getFeishu().getAppSecret().trim();
                    }
                    if (("wecom".equals(provider) || "wechat".equals(provider))
                            && cfg.getWechat() != null && StringUtils.hasText(cfg.getWechat().getSysIdPass())) {
                        return cfg.getWechat().getSysIdPass().trim();
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (StringUtils.hasText(configuredCallbackSecret)) {
            return configuredCallbackSecret.trim();
        }
        return StringUtils.hasText(fallbackJwtSecret) ? fallbackJwtSecret.trim() : "";
    }

    private String resolveCallbackBaseUrl() {
        if (StringUtils.hasText(publicBaseUrl)) {
            return publicBaseUrl.trim().replaceAll("/+$", "");
        }
        return resolveFrontendBaseUrl();
    }

    private String resolveFrontendBaseUrl() {
        if (brandingService != null && StringUtils.hasText(brandingService.getFrontendBaseUrl())) {
            return brandingService.getFrontendBaseUrl().trim().replaceAll("/+$", "");
        }
        if (StringUtils.hasText(publicBaseUrl)) {
            return publicBaseUrl.trim().replaceAll("/+$", "");
        }
        return "http://localhost:5173";
    }

    private String buildTicketDeepLink(Long ticketId, boolean requireMfa) {
        String base = resolveFrontendBaseUrl() + "/ticket/" + ticketId;
        return requireMfa ? base + "?requireMfa=1" : base;
    }

    private String buildSignedCallbackUrl(String callbackBaseUrl, String provider, Long ticketId,
                                          String action, long timestampSec, String nonce, String secret) {
        String sig = signCallbackPayload(provider, ticketId, action, timestampSec, nonce, secret);
        return formatCallbackUrl(callbackBaseUrl, provider, ticketId, action, timestampSec, nonce, sig);
    }

    private static String formatCallbackUrl(String callbackBaseUrl, String provider, Long ticketId,
                                            String action, long timestampSec, String nonce, String signature) {
        String cleanBase = (callbackBaseUrl != null && !callbackBaseUrl.isBlank())
                ? callbackBaseUrl.trim().replaceAll("/+$", "")
                : "";
        return cleanBase + "/api/v1/im/callback/" + normalizeProvider(provider)
                + "?ticketId=" + ticketId
                + "&action=" + URLEncoder.encode(action, StandardCharsets.UTF_8)
                + "&timestamp=" + timestampSec
                + "&nonce=" + URLEncoder.encode(nonce, StandardCharsets.UTF_8)
                + "&signature=" + URLEncoder.encode(signature, StandardCharsets.UTF_8);
    }

    private CardMetadata extractCardMetadata(SqlTicket ticket, SqlTicketDetail detail) {
        if (ticket == null || ticket.getId() == null) {
            throw new BusinessException("A0400", "工单信息不能为空");
        }
        boolean highRisk = isHighRiskTicket(ticket);
        String risk = normalizeRiskLevel(ticket.getRiskLevel(), highRisk);
        int rows = (detail != null && detail.getAffectRowsEstimate() != null) ? detail.getAffectRowsEstimate() : 0;
        String sqlPreview = truncateSqlPreview(detail != null ? detail.getSqlText() : null, MAX_SQL_PREVIEW_CHARS);
        String dbName = StringUtils.hasText(ticket.getDbName()) ? ticket.getDbName().trim() : "默认库";
        String applicant = StringUtils.hasText(ticket.getApplicantName())
                ? ticket.getApplicantName().trim()
                : (StringUtils.hasText(ticket.getApplicantIdCard()) ? ticket.getApplicantIdCard().trim() : "申请人");
        String product = brandingService != null ? brandingService.getProductName() : "稳骥 Pacer";
        String title = "【" + product + " 工单待审批】#" + ticket.getId() + " (" + risk + ")";
        return new CardMetadata(ticket.getId(), title, dbName, applicant, risk, highRisk, rows, sqlPreview);
    }

    private static String normalizeRiskLevel(String raw, boolean highRiskFallback) {
        if (raw != null && !raw.isBlank()) {
            return raw.trim().toUpperCase(Locale.ROOT);
        }
        return highRiskFallback ? "HIGH" : "MEDIUM";
    }

    private static String normalizeProvider(String provider) {
        return provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
    }

    private static String generateNonce() {
        byte[] bytes = new byte[12];
        SECURE_RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private record CardMetadata(Long ticketId, String title, String dbName, String applicant,
                                String riskLevel, boolean highRisk, int estimatedRows, String sqlPreview) {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ImCallbackRequest {
        private Long ticketId;
        private String action;
        private Long timestamp;
        private String nonce;
        private String signature;
        private String actorId;
        private String comment;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ImCallbackResponse {
        private boolean success;
        private boolean requiresWebMfa;
        private String ticketId;
        private String action;
        private String riskLevel;
        private String operator;
        private String deepLinkUrl;
        private String message;
    }
}
