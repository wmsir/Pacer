package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.mapper.SqlTicketDetailMapper;
import com.wmdb.model.NotificationConfigDTO;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SqlTicketDetail;
import com.wmdb.security.OutboundUrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 即时通讯互动审批卡片自动投递桥接服务（P4）
 * <p>
 * 仅针对 SUBMITTED / AUDITING 待审批工单，向已启用的钉钉 / 飞书 / 企业微信群机器人投递带 HMAC 签名
 * 审批与驳回回调按钮的互动卡片，避免与普通 Markdown 通知重复发送。
 * </p>
 */
@Slf4j
@Service
public class ImApprovalCardBridge {

    private static final int HTTP_CONNECT_TIMEOUT_MS = 2000;
    private static final int HTTP_READ_TIMEOUT_MS = 3000;
    private static final int MAX_RESPONSE_BYTES = 4096;

    private final ImInteractiveCardService imInteractiveCardService;
    private final NotificationConfigService notificationConfigService;
    private final OutboundUrlValidator outboundUrlValidator;
    private final SqlTicketDetailMapper sqlTicketDetailMapper;
    private final ObjectMapper objectMapper;

    @Autowired
    public ImApprovalCardBridge(@Lazy ImInteractiveCardService imInteractiveCardService,
                                NotificationConfigService notificationConfigService,
                                OutboundUrlValidator outboundUrlValidator,
                                SqlTicketDetailMapper sqlTicketDetailMapper,
                                ObjectMapper objectMapper) {
        this.imInteractiveCardService = imInteractiveCardService;
        this.notificationConfigService = notificationConfigService;
        this.outboundUrlValidator = outboundUrlValidator;
        this.sqlTicketDetailMapper = sqlTicketDetailMapper;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /**
     * 向已启用的协同机器人通道派发互动审批卡片。
     * <p>
     * 仅在工单状态为 SUBMITTED 或 AUDITING 时触发，绝不向调用方抛出异常。
     * </p>
     *
     * @return 至少一个协同通道成功送达互动审批卡片时返回 {@code true}
     */
    public boolean dispatchInteractiveApprovalCards(SqlTicket ticket, String status) {
        return !dispatchInteractiveApprovalCardsByChannel(ticket, status).isEmpty();
    }

    /**
     * 按通道投递互动审批卡片，并返回成功送达的通道集合（dingtalk / feishu / wecom），
     * 便于上层通知服务针对已成功送达卡片的通道跳过普通 Markdown 重复推送。
     */
    public Set<String> dispatchInteractiveApprovalCardsByChannel(SqlTicket ticket, String status) {
        Set<String> succeeded = new LinkedHashSet<>();
        if (ticket == null || ticket.getId() == null || !isApprovableDispatchStatus(status)) {
            return succeeded;
        }
        if (imInteractiveCardService == null || notificationConfigService == null || outboundUrlValidator == null) {
            return succeeded;
        }

        try {
            NotificationConfigDTO cfg = notificationConfigService.getRawConfig();
            if (cfg == null) {
                return succeeded;
            }

            boolean dingtalkReady = cfg.getDingtalk() != null
                    && Boolean.TRUE.equals(cfg.getDingtalk().getEnabled())
                    && StringUtils.hasText(cfg.getDingtalk().getWebhookUrl());
            boolean feishuReady = cfg.getFeishu() != null
                    && Boolean.TRUE.equals(cfg.getFeishu().getEnabled())
                    && StringUtils.hasText(cfg.getFeishu().getWebhookUrl());
            boolean wecomReady = isWecomWebhookEnabled(cfg.getWechat());

            if (!dingtalkReady && !feishuReady && !wecomReady) {
                return succeeded;
            }

            SqlTicketDetail detail = loadTicketDetailQuietly(ticket.getId());

            if (dingtalkReady && dispatchDingtalkCard(ticket, detail, cfg.getDingtalk())) {
                succeeded.add("dingtalk");
            }
            if (feishuReady && dispatchFeishuCard(ticket, detail, cfg.getFeishu())) {
                succeeded.add("feishu");
            }
            if (wecomReady && dispatchWecomCard(ticket, detail, cfg.getWechat())) {
                succeeded.add("wecom");
            }
        } catch (Throwable t) {
            log.warn("[ImApprovalCardBridge] 派发工单 #{} 互动审批卡片异常（已隔离）: {}",
                    ticket.getId(), t.getMessage());
        }
        return succeeded;
    }

    private boolean dispatchDingtalkCard(SqlTicket ticket, SqlTicketDetail detail,
                                         NotificationConfigDTO.DingtalkConfig dingCfg) {
        try {
            String webhook = dingCfg.getWebhookUrl().trim();
            outboundUrlValidator.validateOrThrow(webhook);
            String finalUrl = buildSignedDingtalkUrl(webhook, trimOrEmpty(dingCfg.getSecret()));
            Map<String, Object> payload = imInteractiveCardService.buildDingtalkActionCard(ticket, detail);
            String json = objectMapper.writeValueAsString(payload);
            HttpPostResult res = postJson(finalUrl, json);
            if (res.statusCode >= 200 && res.statusCode < 300 && !hasNonZeroErrcode(res.body)) {
                log.info("[ImApprovalCardBridge] 钉钉互动审批卡片投递成功: ticketId={}", ticket.getId());
                return true;
            }
            log.warn("[ImApprovalCardBridge] 钉钉互动审批卡片投递失败: ticketId={}, http={}", ticket.getId(), res.statusCode);
        } catch (Throwable t) {
            log.warn("[ImApprovalCardBridge] 钉钉互动审批卡片投递异常: ticketId={}, err={}", ticket.getId(), t.getMessage());
        }
        return false;
    }

    private boolean dispatchFeishuCard(SqlTicket ticket, SqlTicketDetail detail,
                                       NotificationConfigDTO.FeishuConfig feishuCfg) {
        try {
            String webhook = feishuCfg.getWebhookUrl().trim();
            outboundUrlValidator.validateOrThrow(webhook);
            Map<String, Object> payload = new LinkedHashMap<>(
                    imInteractiveCardService.buildFeishuInteractiveCard(ticket, detail));
            String secret = trimOrEmpty(feishuCfg.getSecret());
            if (!secret.isEmpty()) {
                long timestampSec = System.currentTimeMillis() / 1000L;
                payload.put("timestamp", String.valueOf(timestampSec));
                payload.put("sign", signFeishuWebhook(timestampSec, secret));
            }
            String json = objectMapper.writeValueAsString(payload);
            HttpPostResult res = postJson(webhook, json);
            if (res.statusCode >= 200 && res.statusCode < 300 && !hasFeishuError(res.body)) {
                log.info("[ImApprovalCardBridge] 飞书互动审批卡片投递成功: ticketId={}", ticket.getId());
                return true;
            }
            log.warn("[ImApprovalCardBridge] 飞书互动审批卡片投递失败: ticketId={}, http={}", ticket.getId(), res.statusCode);
        } catch (Throwable t) {
            log.warn("[ImApprovalCardBridge] 飞书互动审批卡片投递异常: ticketId={}, err={}", ticket.getId(), t.getMessage());
        }
        return false;
    }

    private boolean dispatchWecomCard(SqlTicket ticket, SqlTicketDetail detail,
                                      NotificationConfigDTO.WechatConfig wechatCfg) {
        try {
            String webhook = wechatCfg.getWebhookUrl().trim();
            outboundUrlValidator.validateOrThrow(webhook);
            Map<String, Object> payload = imInteractiveCardService.buildWecomTemplateCard(ticket, detail);
            String json = objectMapper.writeValueAsString(payload);
            HttpPostResult res = postJson(webhook, json);
            if (res.statusCode >= 200 && res.statusCode < 300 && !hasNonZeroErrcode(res.body)) {
                log.info("[ImApprovalCardBridge] 企微模板审批卡片投递成功: ticketId={}", ticket.getId());
                return true;
            }
            log.warn("[ImApprovalCardBridge] 企微模板审批卡片投递失败: ticketId={}, http={}", ticket.getId(), res.statusCode);
        } catch (Throwable t) {
            log.warn("[ImApprovalCardBridge] 企微模板审批卡片投递异常: ticketId={}, err={}", ticket.getId(), t.getMessage());
        }
        return false;
    }

    /**
     * 可在单测中覆写的无重定向短超时 JSON POST 传输入口（2s 连接 / 3s 读取，严禁自动重定向）。
     */
    protected HttpPostResult postJson(String targetUrl, String jsonBody) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setDoInput(true);
            conn.setConnectTimeout(HTTP_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_READ_TIMEOUT_MS);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String body = readBounded(stream, MAX_RESPONSE_BYTES);
            return new HttpPostResult(code, body);
        } finally {
            conn.disconnect();
        }
    }

    public static String buildSignedDingtalkUrl(String webhook, String secret) throws Exception {
        if (secret == null || secret.isEmpty()) {
            return webhook;
        }
        long timestamp = System.currentTimeMillis();
        String stringToSign = timestamp + "\n" + secret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signData = mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
        String sign = URLEncoder.encode(Base64.getEncoder().encodeToString(signData), StandardCharsets.UTF_8);
        return webhook + (webhook.contains("?") ? "&" : "?") + "timestamp=" + timestamp + "&sign=" + sign;
    }

    public static String signFeishuWebhook(long timestampSec, String secret) throws Exception {
        String stringToSign = timestampSec + "\n" + secret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(new byte[0]));
    }

    private SqlTicketDetail loadTicketDetailQuietly(Long ticketId) {
        if (sqlTicketDetailMapper == null || ticketId == null) {
            return null;
        }
        try {
            return sqlTicketDetailMapper.selectOne(
                    new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"));
        } catch (Exception e) {
            log.debug("[ImApprovalCardBridge] 读取工单明细失败 #{}: {}", ticketId, e.getMessage());
            return null;
        }
    }

    private static boolean isApprovableDispatchStatus(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        String norm = status.trim().toUpperCase(Locale.ROOT);
        return "SUBMITTED".equals(norm) || "AUDITING".equals(norm);
    }

    private static boolean isWecomWebhookEnabled(NotificationConfigDTO.WechatConfig cfg) {
        if (cfg == null || !Boolean.TRUE.equals(cfg.getEnabled()) || !StringUtils.hasText(cfg.getWebhookUrl())) {
            return false;
        }
        String mode = StringUtils.hasText(cfg.getMode()) ? cfg.getMode().trim().toUpperCase(Locale.ROOT) : "WEBHOOK";
        return "WEBHOOK".equals(mode);
    }

    private static boolean hasNonZeroErrcode(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        String compact = body.replaceAll("\\s+", "");
        return compact.contains("\"errcode\":") && !compact.contains("\"errcode\":0");
    }

    private static boolean hasFeishuError(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        String compact = body.replaceAll("\\s+", "");
        if (compact.contains("\"code\":") && !compact.contains("\"code\":0")) {
            return true;
        }
        if (compact.contains("\"StatusCode\":") && !compact.contains("\"StatusCode\":0")) {
            return true;
        }
        return compact.contains("\"errcode\":") && !compact.contains("\"errcode\":0");
    }

    private static String readBounded(InputStream in, int maxBytes) {
        if (in == null) {
            return "";
        }
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) != -1 && total < maxBytes) {
                int toWrite = Math.min(n, maxBytes - total);
                out.write(buf, 0, toWrite);
                total += toWrite;
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static String trimOrEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    public record HttpPostResult(int statusCode, String body) {
    }
}
