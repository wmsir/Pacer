package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.NotificationConfigDTO;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.utils.BoundedTtlCache;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 消息通知与告警综合管理服务
 * <p>
 * 1. 所有外部出口 URL 强制经 OutboundUrlValidator 进行 SSRF/DNS 校验并禁用重定向；
 * 2. 变更目标端点 URL 时若密钥为掩码 (****)，严禁复用旧密钥；
 * 3. SOAP CDATA 严格转义 ]]> 为 ]]]]><![CDATA[>；
 * 4. 连接/读取超时缩短至 2s/3s，不回显外部原始 HTTP 响应体；
 * 5. 未配置通道默认 enabled=false，移除不可达硬编码内网地址与默认口令。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationConfigService {

    private static final int HTTP_CONNECT_TIMEOUT_MS = 2000;
    private static final int HTTP_READ_TIMEOUT_MS = 3000;
    private static final String CONFIG_FILE_PATH = "config/notification_config.json";

    private final ObjectMapper objectMapper;
    private final OutboundUrlValidator outboundUrlValidator;
    private final BoundedTtlCache<String, Long> userPushFrequencyTracker =
            new BoundedTtlCache<>(10_000, 3600_000L);

    @Lazy
    @Autowired(required = false)
    private SmsDeliveryService smsDeliveryService;

    @Autowired(required = false)
    private BrandingService brandingService;

    @Lazy
    @Autowired(required = false)
    private EmailService emailService;

    private NotificationConfigDTO currentConfig;

    private String productName() {
        return brandingService != null ? brandingService.getProductName() : "稳骥 Pacer";
    }

    public synchronized NotificationConfigDTO getConfig() {
        if (currentConfig == null) {
            currentConfig = loadConfigFromFile();
        }
        return maskSecrets(currentConfig);
    }

    public synchronized NotificationConfigDTO getRawConfig() {
        if (currentConfig == null) {
            currentConfig = loadConfigFromFile();
        }
        return currentConfig;
    }

    public synchronized void saveConfig(NotificationConfigDTO newConfig) {
        if (newConfig == null) return;

        NotificationConfigDTO old = getRawConfig();

        // WeChat: 校验 URL + 修改端点时禁止沿用掩码密钥
        if (newConfig.getWechat() != null) {
            String newUrl = trimOrEmpty(newConfig.getWechat().getWsdlEndpoint());
            String oldUrl = (old != null && old.getWechat() != null) ? trimOrEmpty(old.getWechat().getWsdlEndpoint()) : "";
            if (!newUrl.isEmpty()) {
                outboundUrlValidator.validateOrThrow(newUrl);
            }
            if (isMasked(newConfig.getWechat().getSysIdPass())) {
                if (!newUrl.equalsIgnoreCase(oldUrl)) {
                    throw new BusinessException("A0400", "修改企业微信端点地址后请重新输入认证密码，禁止复用脱敏密钥");
                }
                if (old != null && old.getWechat() != null) {
                    newConfig.getWechat().setSysIdPass(old.getWechat().getSysIdPass());
                }
            }
        }

        // DingTalk: 校验 URL + 修改端点时禁止沿用掩码密钥
        if (newConfig.getDingtalk() != null) {
            String newUrl = trimOrEmpty(newConfig.getDingtalk().getWebhookUrl());
            String oldUrl = (old != null && old.getDingtalk() != null) ? trimOrEmpty(old.getDingtalk().getWebhookUrl()) : "";
            if (!newUrl.isEmpty()) {
                outboundUrlValidator.validateOrThrow(newUrl);
            }
            if (isMasked(newConfig.getDingtalk().getSecret())) {
                if (!newUrl.equalsIgnoreCase(oldUrl)) {
                    throw new BusinessException("A0400", "修改钉钉 Webhook 地址后请重新输入加签密钥，禁止复用脱敏密钥");
                }
                if (old != null && old.getDingtalk() != null) {
                    newConfig.getDingtalk().setSecret(old.getDingtalk().getSecret());
                }
            }
        }

        // Feishu: 校验 URL + 修改端点时禁止沿用掩码密钥
        if (newConfig.getFeishu() != null) {
            String newUrl = trimOrEmpty(newConfig.getFeishu().getWebhookUrl());
            String oldUrl = (old != null && old.getFeishu() != null) ? trimOrEmpty(old.getFeishu().getWebhookUrl()) : "";
            if (!newUrl.isEmpty()) {
                outboundUrlValidator.validateOrThrow(newUrl);
            }
            boolean endpointChanged = !newUrl.equalsIgnoreCase(oldUrl);
            if (isMasked(newConfig.getFeishu().getSecret())) {
                if (endpointChanged) {
                    throw new BusinessException("A0400", "修改飞书 Webhook 地址后请重新输入签名密钥，禁止复用脱敏密钥");
                }
                if (old != null && old.getFeishu() != null) {
                    newConfig.getFeishu().setSecret(old.getFeishu().getSecret());
                }
            }
            if (isMasked(newConfig.getFeishu().getAppSecret())) {
                if (endpointChanged) {
                    throw new BusinessException("A0400", "修改飞书端点后请重新输入 AppSecret，禁止复用脱敏密钥");
                }
                if (old != null && old.getFeishu() != null) {
                    newConfig.getFeishu().setAppSecret(old.getFeishu().getAppSecret());
                }
            }
        }

        // SMS
        if (newConfig.getSms() != null) {
            String newUrl = trimOrEmpty(newConfig.getSms().getCustomApiEndpoint());
            String oldUrl = (old != null && old.getSms() != null) ? trimOrEmpty(old.getSms().getCustomApiEndpoint()) : "";
            if (!newUrl.isEmpty()) {
                outboundUrlValidator.validateOrThrow(newUrl);
            }
            if (old != null && old.getSms() != null) {
                if (isMasked(newConfig.getSms().getAliyunAccessKeySecret())) {
                    newConfig.getSms().setAliyunAccessKeySecret(old.getSms().getAliyunAccessKeySecret());
                }
                if (isMasked(newConfig.getSms().getTencentSecretKey())) {
                    newConfig.getSms().setTencentSecretKey(old.getSms().getTencentSecretKey());
                }
                if (isMasked(newConfig.getSms().getCustomApiKey())) {
                    if (!newUrl.equalsIgnoreCase(oldUrl)) {
                        throw new BusinessException("A0400", "修改自定义短信网关地址后请重新输入 API Key，禁止复用脱敏密钥");
                    }
                    newConfig.getSms().setCustomApiKey(old.getSms().getCustomApiKey());
                }
            }
        }

        // VoiceCall: 强制校验出口 URL + 修改端点时禁止沿用掩码密钥
        if (newConfig.getVoiceCall() != null) {
            String newEp = trimOrEmpty(newConfig.getVoiceCall().getEndpoint());
            String oldEp = (old != null && old.getVoiceCall() != null) ? trimOrEmpty(old.getVoiceCall().getEndpoint()) : "";
            if (!newEp.isEmpty()) {
                outboundUrlValidator.validateOrThrow(newEp);
            }
            if (isMasked(newConfig.getVoiceCall().getAccessKeySecret())) {
                if (!newEp.equalsIgnoreCase(oldEp)) {
                    throw new BusinessException("A0400", "修改语音网关地址后请重新输入密钥，禁止复用脱敏密钥");
                }
                if (old != null && old.getVoiceCall() != null) {
                    newConfig.getVoiceCall().setAccessKeySecret(old.getVoiceCall().getAccessKeySecret());
                }
            }
        }

        this.currentConfig = newConfig;
        saveConfigToFile(newConfig);
        log.info("[消息通知配置] 成功更新全局通知与告警通道配置！");
    }

    public NotificationConfigDTO.TestChannelResponse testChannel(NotificationConfigDTO.TestChannelRequest request) {
        long startTime = System.currentTimeMillis();
        NotificationConfigDTO.TestChannelResponse response = new NotificationConfigDTO.TestChannelResponse();
        NotificationConfigDTO cfg = getRawConfig();

        String channel = request.getChannel() != null ? request.getChannel().toUpperCase(Locale.ROOT) : "WECHAT";
        String target = StringUtils.hasText(request.getTarget()) ? request.getTarget().trim() : "test_user";
        String brand = productName();
        String content = StringUtils.hasText(request.getMessage()) ? request.getMessage() : "【" + brand + " 测试】这是一条来自数据库治理平台的通道健康自检消息。";

        try {
            switch (channel) {
                case "WECHAT" -> {
                    NotificationConfigDTO.WechatConfig wCfg = cfg.getWechat();
                    String mode = (wCfg != null && StringUtils.hasText(wCfg.getMode())) ? wCfg.getMode().trim().toUpperCase(Locale.ROOT) : "WEBHOOK";
                    if ("WEBHOOK".equals(mode) || (wCfg != null && StringUtils.hasText(wCfg.getWebhookUrl()) && !StringUtils.hasText(wCfg.getWsdlEndpoint()))) {
                        String webhook = wCfg != null ? trimOrEmpty(wCfg.getWebhookUrl()) : "";
                        if (webhook.isEmpty()) {
                            response.setSuccess(false);
                            response.setMessage("未配置企业微信群机器人 Webhook 地址，请先填写并保存");
                            response.setLatencyMs(System.currentTimeMillis() - startTime);
                            return response;
                        }
                        outboundUrlValidator.validateOrThrow(webhook);
                        Map<String, Object> payload = Map.of(
                                "msgtype", "markdown",
                                "markdown", Map.of("content", "### " + brand + " 企微群机器人连通测试\n" + content + "\n> 发送时间: " + new Date())
                        );
                        HttpURLConnection conn = openSafePostConnection(webhook, "application/json; charset=UTF-8");
                        try (OutputStream os = conn.getOutputStream()) {
                            os.write(objectMapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
                        }
                        int code = conn.getResponseCode();
                        String respStr = readStreamBounded(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream(), 4096);
                        conn.disconnect();
                        response.setLatencyMs(System.currentTimeMillis() - startTime);
                        if (code == 200 && (respStr.contains("\"errcode\":0") || respStr.isEmpty())) {
                            response.setSuccess(true);
                            response.setMessage("企业微信群机器人 Webhook 推送测试成功！");
                        } else {
                            response.setSuccess(false);
                            response.setMessage("企业微信群机器人返回 HTTP " + code + "，请核对 Webhook Key");
                        }
                        return response;
                    }
                    String wsdl = (wCfg != null && StringUtils.hasText(wCfg.getWsdlEndpoint())) ? wCfg.getWsdlEndpoint().trim() : "";
                    if (wsdl.isEmpty()) {
                        response.setSuccess(false);
                        response.setMessage("未配置企业微信群机器人 Webhook 或 WebService 地址，请先填写并保存");
                        response.setLatencyMs(System.currentTimeMillis() - startTime);
                        return response;
                    }
                    String endpoint = wsdl.replace("?wsdl", "").replace("?WSDL", "");
                    outboundUrlValidator.validateOrThrow(endpoint);

                    String sysId = (wCfg != null && StringUtils.hasText(wCfg.getSysId())) ? wCfg.getSysId() : "";
                    String sysIdPass = (wCfg != null && StringUtils.hasText(wCfg.getSysIdPass())) ? wCfg.getSysIdPass() : "";
                    String sysFlag = (wCfg != null && StringUtils.hasText(wCfg.getSysFlag())) ? wCfg.getSysFlag() : "1";
                    String sysMessageId = UUID.randomUUID().toString().replace("-", "");

                    String soapXml = buildWechatSoapXml(sysId, sysIdPass, sysFlag, content, sysMessageId, target);

                    HttpURLConnection conn = openSafePostConnection(endpoint, "text/xml; charset=UTF-8");
                    conn.setRequestProperty("SOAPAction", "\"\"");
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(soapXml.getBytes(StandardCharsets.UTF_8));
                    }

                    int code = conn.getResponseCode();
                    drainStreamQuietly(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
                    conn.disconnect();

                    response.setLatencyMs(System.currentTimeMillis() - startTime);
                    if (code == 200) {
                        response.setSuccess(true);
                        response.setMessage("企业微信 WebService 消息推送测试成功！目标 ERP: [" + target + "]");
                    } else {
                        response.setSuccess(false);
                        response.setMessage("企业微信端点返回 HTTP " + code + " 错误，请核对配置凭据与接收人账号");
                    }
                }
                case "DINGTALK" -> {
                    NotificationConfigDTO.DingtalkConfig dCfg = cfg.getDingtalk();
                    String webhook = dCfg != null ? trimOrEmpty(dCfg.getWebhookUrl()) : "";
                    String secret = dCfg != null ? trimOrEmpty(dCfg.getSecret()) : "";
                    if (webhook.isEmpty()) {
                        response.setSuccess(false);
                        response.setMessage("未配置钉钉 Webhook 机器人地址，请先填写");
                        response.setLatencyMs(System.currentTimeMillis() - startTime);
                        return response;
                    }
                    outboundUrlValidator.validateOrThrow(webhook);

                    String finalUrl = buildSignedDingtalkUrl(webhook, secret);
                    Map<String, Object> payload = Map.of(
                            "msgtype", "markdown",
                            "markdown", Map.of(
                                    "title", brand + " 数据库告警通知测试",
                                    "text", "### 🔔 " + brand + " 通知通道健康测试\n\n" + content + "\n\n> 发送时间: " + new Date()
                            )
                    );

                    HttpURLConnection conn = openSafePostConnection(finalUrl, "application/json; charset=UTF-8");
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(objectMapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
                    }

                    int code = conn.getResponseCode();
                    String respStr = readStreamBounded(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream(), 4096);
                    conn.disconnect();
                    response.setLatencyMs(System.currentTimeMillis() - startTime);

                    if (code == 200 && respStr.contains("\"errcode\":0")) {
                        response.setSuccess(true);
                        response.setMessage("钉钉群机器人消息发送成功！");
                    } else {
                        log.warn("[钉钉测试] 接口返回 HTTP {}", code);
                        response.setSuccess(false);
                        response.setMessage("钉钉接口调用失败 (HTTP " + code + ")，请核对 Webhook 与加签密钥");
                    }
                }
                case "FEISHU" -> {
                    NotificationConfigDTO.FeishuConfig fCfg = cfg.getFeishu();
                    String webhook = fCfg != null ? trimOrEmpty(fCfg.getWebhookUrl()) : "";
                    String secret = fCfg != null ? trimOrEmpty(fCfg.getSecret()) : "";
                    if (webhook.isEmpty()) {
                        response.setSuccess(false);
                        response.setMessage("未配置飞书群机器人 Webhook 地址，请先填写");
                        response.setLatencyMs(System.currentTimeMillis() - startTime);
                        return response;
                    }
                    outboundUrlValidator.validateOrThrow(webhook);

                    Map<String, Object> payload = buildFeishuCardPayload("【" + brand + " 飞书通知通道测试】",
                            "**状态**：正常运行\n**测试内容**：" + content + "\n**发送时间**：" + new Date(), "blue", null, secret);

                    HttpURLConnection conn = openSafePostConnection(webhook, "application/json; charset=UTF-8");
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(objectMapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
                    }

                    int code = conn.getResponseCode();
                    String respStr = readStreamBounded(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream(), 4096);
                    conn.disconnect();
                    response.setLatencyMs(System.currentTimeMillis() - startTime);

                    if (code == 200 && (respStr.contains("\"code\":0") || respStr.contains("\"StatusCode\":0") || respStr.contains("\"errcode\":0"))) {
                        response.setSuccess(true);
                        response.setMessage("飞书群机器人消息推送测试成功！");
                    } else {
                        log.warn("[飞书测试] 接口返回 HTTP {}", code);
                        response.setSuccess(false);
                        response.setMessage("飞书接口调用失败 (HTTP " + code + ")，请核对 Webhook 与加签密钥");
                    }
                }
                case "SMS" -> {
                    if (smsDeliveryService == null || !smsDeliveryService.isSmsConfigured()) {
                        response.setLatencyMs(System.currentTimeMillis() - startTime);
                        response.setSuccess(false);
                        response.setMessage("短信通道尚未完整配置或未开启（需保存并启用阿里云、腾讯云或自定义 HTTP 短信网关参数后再测试）");
                        return response;
                    }
                    if (!StringUtils.hasText(request.getTarget()) || !request.getTarget().trim().matches("^1[3-9]\\d{9}$")) {
                        response.setLatencyMs(System.currentTimeMillis() - startTime);
                        response.setSuccess(false);
                        response.setMessage("请输入有效的 11 位测试接收手机号");
                        return response;
                    }
                    SmsDeliveryService.SmsSendResult smsRes = smsDeliveryService.sendTemplateSms(
                            request.getTarget().trim(), null, Map.of("code", "000000"));
                    response.setLatencyMs(System.currentTimeMillis() - startTime);
                    response.setSuccess(smsRes.success());
                    response.setMessage(smsRes.message());
                }
                case "VOICE_CALL" -> {
                    NotificationConfigDTO.VoiceCallConfig vCfg = cfg.getVoiceCall();
                    String endpoint = vCfg != null ? trimOrEmpty(vCfg.getEndpoint()) : "";
                    if (vCfg == null || !Boolean.TRUE.equals(vCfg.getEnabled()) || endpoint.isEmpty()) {
                        response.setLatencyMs(System.currentTimeMillis() - startTime);
                        response.setSuccess(false);
                        response.setMessage("紧急语音外呼尚未配置真实网关端点或未开启；请填写企业 SIP / 语音回调网关 HTTPS 地址并保存后再测试");
                        return response;
                    }
                    outboundUrlValidator.validateOrThrow(endpoint);
                    Map<String, Object> voicePayload = Map.of(
                            "phone", target,
                            "templateCode", trimOrEmpty(vCfg.getTemplateCode()),
                            "calledShowNumber", trimOrEmpty(vCfg.getCalledShowNumber()),
                            "message", content
                    );
                    HttpURLConnection conn = openSafePostConnection(endpoint, "application/json; charset=UTF-8");
                    if (StringUtils.hasText(vCfg.getAccessKeySecret())) {
                        conn.setRequestProperty("Authorization", "Bearer " + vCfg.getAccessKeySecret());
                    }
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(objectMapper.writeValueAsString(voicePayload).getBytes(StandardCharsets.UTF_8));
                    }
                    int code = conn.getResponseCode();
                    drainStreamQuietly(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
                    conn.disconnect();
                    response.setLatencyMs(System.currentTimeMillis() - startTime);
                    if (code >= 200 && code < 300) {
                        response.setSuccess(true);
                        response.setMessage("语音外呼网关请求成功（HTTP " + code + "）");
                    } else {
                        response.setSuccess(false);
                        response.setMessage("语音外呼网关返回 HTTP " + code + "，请核对网关地址与鉴权凭据");
                    }
                }
                case "WEBHOOK" -> {
                    NotificationConfigDTO.GenericWebhookConfig gCfg = cfg.getGenericWebhook();
                    String url = gCfg != null ? trimOrEmpty(gCfg.getUrl()) : "";
                    if (url.isEmpty()) {
                        response.setSuccess(false);
                        response.setMessage("未配置通用 Webhook URL，请先填写并保存");
                        response.setLatencyMs(System.currentTimeMillis() - startTime);
                        return response;
                    }
                    boolean ok = sendGenericWebhook("TEST", brand + " 通用 Webhook 连通性测试", content, null);
                    response.setLatencyMs(System.currentTimeMillis() - startTime);
                    response.setSuccess(ok);
                    response.setMessage(ok ? "通用 Webhook 推送测试成功！" : "通用 Webhook 请求失败，请检查地址与签名校验逻辑");
                }
                case "EMAIL" -> {
                    if (emailService == null || !emailService.isEmailConfigured()) {
                        response.setSuccess(false);
                        response.setMessage("SMTP 邮件发件服务尚未配置，请先配置环境变量 WMDB_MAIL_HOST / USERNAME / PASSWORD");
                        response.setLatencyMs(System.currentTimeMillis() - startTime);
                        return response;
                    }
                    if (!StringUtils.hasText(target) || !target.contains("@")) {
                        response.setSuccess(false);
                        response.setMessage("请输入有效的测试接收邮箱地址");
                        response.setLatencyMs(System.currentTimeMillis() - startTime);
                        return response;
                    }
                    boolean ok = emailService.sendHtmlEmail(target, "【" + brand + "】工单邮件通知通道测试",
                            "<p>" + content + "</p><p style='color:#64748b;font-size:12px;'>发送时间：" + new Date() + "</p>");
                    response.setLatencyMs(System.currentTimeMillis() - startTime);
                    response.setSuccess(ok);
                    response.setMessage(ok ? "测试邮件已发送至 " + target : "测试邮件发送失败，请检查 SMTP 配置");
                }
                default -> {
                    response.setSuccess(false);
                    response.setMessage("不支持的通知渠道类型: " + channel);
                }
            }
        } catch (BusinessException be) {
            response.setSuccess(false);
            response.setLatencyMs(System.currentTimeMillis() - startTime);
            response.setMessage(be.getMessage());
        } catch (Exception e) {
            log.warn("[通道测试] 渠道 {} 测试异常: {}", channel, e.getMessage());
            response.setSuccess(false);
            response.setLatencyMs(System.currentTimeMillis() - startTime);
            response.setMessage("通道测试连接失败，请检查网络可达性与通道配置");
        }

        return response;
    }

    public void sendWecomWebhookMessage(String markdownText) {
        NotificationConfigDTO cfg = getRawConfig();
        if (cfg.getWechat() == null || !Boolean.TRUE.equals(cfg.getWechat().getEnabled())) return;
        String webhook = trimOrEmpty(cfg.getWechat().getWebhookUrl());
        if (webhook.isEmpty()) return;
        try {
            outboundUrlValidator.validateOrThrow(webhook);
            Map<String, Object> payload = Map.of(
                    "msgtype", "markdown",
                    "markdown", Map.of("content", markdownText)
            );
            HttpURLConnection conn = openSafePostConnection(webhook, "application/json; charset=UTF-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(objectMapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            drainStreamQuietly(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            conn.disconnect();
        } catch (Exception e) {
            log.warn("[企微群机器人] 发送消息异常: {}", e.getMessage());
        }
    }

    public boolean sendGenericWebhook(String eventType, String title, String content, Long ticketId) {
        NotificationConfigDTO cfg = getRawConfig();
        NotificationConfigDTO.GenericWebhookConfig gCfg = cfg.getGenericWebhook();
        if (gCfg == null || !StringUtils.hasText(gCfg.getUrl())) return false;
        try {
            String url = gCfg.getUrl().trim();
            outboundUrlValidator.validateOrThrow(url);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("source", productName());
            body.put("event", eventType != null ? eventType : "TICKET_EVENT");
            body.put("ticketId", ticketId);
            body.put("title", title);
            body.put("content", content);
            body.put("timestamp", System.currentTimeMillis());
            byte[] jsonBytes = objectMapper.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);

            HttpURLConnection conn = openSafePostConnection(url, "application/json; charset=UTF-8");
            if (StringUtils.hasText(gCfg.getSecret())) {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(gCfg.getSecret().trim().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                String sig = HexFormat.of().formatHex(mac.doFinal(jsonBytes));
                conn.setRequestProperty("X-Pacer-Signature", "sha256=" + sig);
            }
            if (StringUtils.hasText(gCfg.getCustomAuthHeader())) {
                conn.setRequestProperty("Authorization", gCfg.getCustomAuthHeader().trim());
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonBytes);
            }
            int code = conn.getResponseCode();
            drainStreamQuietly(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            conn.disconnect();
            return code >= 200 && code < 300;
        } catch (Exception e) {
            log.warn("[通用 Webhook] 推送失败: {}", e.getMessage());
            return false;
        }
    }

    public void sendDingtalkMessage(String title, String markdownText) {
        NotificationConfigDTO cfg = getRawConfig();
        if (cfg.getDingtalk() == null || !Boolean.TRUE.equals(cfg.getDingtalk().getEnabled())) {
            return;
        }
        try {
            String webhook = trimOrEmpty(cfg.getDingtalk().getWebhookUrl());
            if (webhook.isEmpty()) return;
            outboundUrlValidator.validateOrThrow(webhook);

            String finalUrl = buildSignedDingtalkUrl(webhook, trimOrEmpty(cfg.getDingtalk().getSecret()));
            Map<String, Object> payload = Map.of(
                    "msgtype", "markdown",
                    "markdown", Map.of("title", title, "text", markdownText)
            );

            HttpURLConnection conn = openSafePostConnection(finalUrl, "application/json; charset=UTF-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(objectMapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
            }
            conn.getResponseCode();
            conn.disconnect();
        } catch (Exception e) {
            log.warn("[钉钉推送] 发送群消息异常: {}", e.getMessage());
        }
    }

    public void sendFeishuMessage(String title, String markdownText, String status, Long ticketId) {
        NotificationConfigDTO cfg = getRawConfig();
        if (cfg.getFeishu() == null || !Boolean.TRUE.equals(cfg.getFeishu().getEnabled())) {
            return;
        }
        try {
            String webhook = trimOrEmpty(cfg.getFeishu().getWebhookUrl());
            if (webhook.isEmpty()) return;
            outboundUrlValidator.validateOrThrow(webhook);

            String templateColor = switch (status != null ? status.toUpperCase(Locale.ROOT) : "INFO") {
                case "APPROVED", "EXECUTED" -> "green";
                case "FAILED", "REJECTED", "TERMINATED" -> "red";
                case "AUDITING", "SUBMITTED" -> "orange";
                default -> "blue";
            };
            Map<String, Object> payload = buildFeishuCardPayload(title, markdownText, templateColor, ticketId, trimOrEmpty(cfg.getFeishu().getSecret()));

            HttpURLConnection conn = openSafePostConnection(webhook, "application/json; charset=UTF-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(objectMapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
            }
            conn.getResponseCode();
            conn.disconnect();
        } catch (Exception e) {
            log.warn("[飞书推送] 发送群消息异常: {}", e.getMessage());
        }
    }

    public void sendSmsMessage(String phone, String templateCode, Map<String, String> templateParams) {
        NotificationConfigDTO cfg = getRawConfig();
        if (cfg.getSms() == null || !Boolean.TRUE.equals(cfg.getSms().getEnabled())) return;
        if (smsDeliveryService == null || !smsDeliveryService.isSmsConfigured()) {
            log.warn("[移动短信服务] 短信开关已开但未配置有效厂商凭据，跳过下发");
            return;
        }
        SmsDeliveryService.SmsSendResult res = smsDeliveryService.sendTemplateSms(phone, templateCode, templateParams);
        if (!res.success()) {
            log.warn("[移动短信服务] 短信发送失败: provider={}, reason={}", cfg.getSms().getProvider(), res.message());
        }
    }

    public void triggerEmergencyVoiceCall(String phone, String ticketTitle) {
        NotificationConfigDTO cfg = getRawConfig();
        NotificationConfigDTO.VoiceCallConfig vCfg = cfg.getVoiceCall();
        if (vCfg == null || !Boolean.TRUE.equals(vCfg.getEnabled())) return;
        String endpoint = trimOrEmpty(vCfg.getEndpoint());
        if (endpoint.isEmpty()) {
            log.warn("[紧急电话外呼] 未配置真实语音外呼网关端点，跳过触发: title={}", ticketTitle);
            return;
        }
        try {
            outboundUrlValidator.validateOrThrow(endpoint);
            Map<String, Object> payload = Map.of(
                    "phone", phone != null ? phone : "",
                    "templateCode", trimOrEmpty(vCfg.getTemplateCode()),
                    "calledShowNumber", trimOrEmpty(vCfg.getCalledShowNumber()),
                    "title", ticketTitle != null ? ticketTitle : ""
            );
            HttpURLConnection conn = openSafePostConnection(endpoint, "application/json; charset=UTF-8");
            if (StringUtils.hasText(vCfg.getAccessKeySecret())) {
                conn.setRequestProperty("Authorization", "Bearer " + vCfg.getAccessKeySecret());
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(objectMapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            drainStreamQuietly(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            conn.disconnect();
            log.info("[紧急电话外呼] 语音告警网关响应 HTTP {}: title={}", code, ticketTitle);
        } catch (Exception e) {
            log.warn("[紧急电话外呼] 调用语音网关失败: {}", e.getMessage());
        }
    }

    public static String escapeCdata(String content) {
        if (content == null) return "";
        return content.replace("]]>", "]]]]><![CDATA[>");
    }

    public static String buildWechatSoapXml(String sysId, String sysIdPass, String sysFlag,
                                            String content, String sysMessageId, String userNum) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<soapenv:Envelope xmlns:soapenv=\"http://schemas.xmlsoap.org/soap/envelope/\" xmlns:ser=\"http://service.external.wechat.com/\">\n" +
                "  <soapenv:Header/>\n" +
                "  <soapenv:Body>\n" +
                "    <ser:sendMarkdownMsg>\n" +
                "      <arg0>\n" +
                "        <sys_id>" + escapeXml(sysId) + "</sys_id>\n" +
                "        <sys_id_pass>" + escapeXml(sysIdPass) + "</sys_id_pass>\n" +
                "        <sys_flag>" + escapeXml(sysFlag) + "</sys_flag>\n" +
                "        <msgType>markdown</msgType>\n" +
                "        <userType>2</userType>\n" +
                "        <content><![CDATA[" + escapeCdata(content) + "]]></content>\n" +
                "        <sys_message_id>" + escapeXml(sysMessageId) + "</sys_message_id>\n" +
                "        <userNum>" + escapeXml(userNum) + "</userNum>\n" +
                "      </arg0>\n" +
                "    </ser:sendMarkdownMsg>\n" +
                "  </soapenv:Body>\n" +
                "</soapenv:Envelope>";
    }

    private HttpURLConnection openSafePostConnection(String targetUrl, String contentType) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setDoInput(true);
        conn.setConnectTimeout(HTTP_CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(HTTP_READ_TIMEOUT_MS);
        conn.setRequestProperty("Content-Type", contentType);
        return conn;
    }

    private String buildSignedDingtalkUrl(String webhook, String secret) throws Exception {
        if (secret == null || secret.isEmpty()) return webhook;
        long timestamp = System.currentTimeMillis();
        String stringToSign = timestamp + "\n" + secret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signData = mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
        String sign = URLEncoder.encode(Base64.getEncoder().encodeToString(signData), StandardCharsets.UTF_8);
        return webhook + (webhook.contains("?") ? "&" : "?") + "timestamp=" + timestamp + "&sign=" + sign;
    }

    private Map<String, Object> buildFeishuCardPayload(String title, String markdownText, String templateColor, Long ticketId, String secret) throws Exception {
        Map<String, Object> payload = new HashMap<>();
        if (secret != null && !secret.isEmpty()) {
            long timestamp = System.currentTimeMillis() / 1000;
            String stringToSign = timestamp + "\n" + secret;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String sign = Base64.getEncoder().encodeToString(mac.doFinal(new byte[]{}));
            payload.put("timestamp", String.valueOf(timestamp));
            payload.put("sign", sign);
        }
        payload.put("msg_type", "interactive");
        Map<String, Object> card = new HashMap<>();
        card.put("config", Map.of("wide_screen_mode", true));
        card.put("header", Map.of(
                "title", Map.of("tag", "plain_text", "content", title),
                "template", templateColor
        ));
        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(Map.of("tag", "markdown", "content", markdownText));
        card.put("elements", elements);
        payload.put("card", card);
        return payload;
    }

    private NotificationConfigDTO loadConfigFromFile() {
        File file = new File(CONFIG_FILE_PATH);
        if (file.exists()) {
            try {
                return objectMapper.readValue(file, NotificationConfigDTO.class);
            } catch (Exception e) {
                log.warn("[消息通知配置] 加载配置文件失败，将使用默认禁用配置: {}", e.getMessage());
            }
        }
        return buildDefaultConfig();
    }

    private void saveConfigToFile(NotificationConfigDTO config) {
        try {
            File file = new File(CONFIG_FILE_PATH);
            File dir = file.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(file, config);
        } catch (Exception e) {
            log.error("[消息通知配置] 持久化配置文件失败: {}", e.getMessage());
        }
    }

    /**
     * S11: 未显式配置的外部通知通道默认 enabled=false，移除硬编码不可达地址与明文演示口令
     */
    private NotificationConfigDTO buildDefaultConfig() {
        return NotificationConfigDTO.builder()
                .wechat(NotificationConfigDTO.WechatConfig.builder()
                        .enabled(false)
                        .mode("WEBSERVICE")
                        .wsdlEndpoint("")
                        .sysId("")
                        .sysIdPass("")
                        .sysFlag("1")
                        .retryTimes(1)
                        .frequencyLimit(30)
                        .build())
                .dingtalk(NotificationConfigDTO.DingtalkConfig.builder()
                        .enabled(false)
                        .webhookUrl("")
                        .secret("")
                        .atAll(false)
                        .frequencyLimit(60)
                        .build())
                .feishu(NotificationConfigDTO.FeishuConfig.builder()
                        .enabled(false)
                        .mode("WEBHOOK")
                        .webhookUrl("")
                        .secret("")
                        .frequencyLimit(60)
                        .build())
                .sms(NotificationConfigDTO.SmsConfig.builder()
                        .enabled(false)
                        .provider("ALIYUN")
                        .signName("")
                        .templateCode("")
                        .dailyLimitPerUser(20)
                        .retryTimes(1)
                        .build())
                .voiceCall(NotificationConfigDTO.VoiceCallConfig.builder()
                        .enabled(false)
                        .provider("ALIYUN")
                        .endpoint("")
                        .emergencyContacts(Collections.emptyList())
                        .triggerEvents(List.of("TICKET_FAILED_P0", "INSTANCE_DOWN"))
                        .build())
                .policy(NotificationConfigDTO.PolicyConfig.builder()
                        .notifyOnSubmit(true)
                        .notifyOnAudited(true)
                        .notifyOnExecuted(true)
                        .notifyOnFailed(true)
                        .notifyOnRiskIntercept(true)
                        .quietHoursEnabled(false)
                        .quietHoursStart("22:00")
                        .quietHoursEnd("08:00")
                        .dailyNotifyUseIm(true)
                        .urgeNotifyUseSms(false)
                        .emergencyUseVoiceCall(false)
                        .failedNotifyUseSms(false)
                        .build())
                .build();
    }

    private NotificationConfigDTO maskSecrets(NotificationConfigDTO source) {
        if (source == null) return null;
        try {
            String json = objectMapper.writeValueAsString(source);
            NotificationConfigDTO copy = objectMapper.readValue(json, NotificationConfigDTO.class);
            if (copy.getWechat() != null && StringUtils.hasText(copy.getWechat().getSysIdPass())) {
                copy.getWechat().setSysIdPass(maskSecret(copy.getWechat().getSysIdPass()));
            }
            if (copy.getDingtalk() != null && StringUtils.hasText(copy.getDingtalk().getSecret())) {
                copy.getDingtalk().setSecret(maskSecret(copy.getDingtalk().getSecret()));
            }
            if (copy.getFeishu() != null && StringUtils.hasText(copy.getFeishu().getSecret())) {
                copy.getFeishu().setSecret(maskSecret(copy.getFeishu().getSecret()));
            }
            if (copy.getFeishu() != null && StringUtils.hasText(copy.getFeishu().getAppSecret())) {
                copy.getFeishu().setAppSecret(maskSecret(copy.getFeishu().getAppSecret()));
            }
            if (copy.getSms() != null) {
                if (StringUtils.hasText(copy.getSms().getAliyunAccessKeySecret())) {
                    copy.getSms().setAliyunAccessKeySecret(maskSecret(copy.getSms().getAliyunAccessKeySecret()));
                }
                if (StringUtils.hasText(copy.getSms().getTencentSecretKey())) {
                    copy.getSms().setTencentSecretKey(maskSecret(copy.getSms().getTencentSecretKey()));
                }
                if (StringUtils.hasText(copy.getSms().getCustomApiKey())) {
                    copy.getSms().setCustomApiKey(maskSecret(copy.getSms().getCustomApiKey()));
                }
            }
            if (copy.getVoiceCall() != null && StringUtils.hasText(copy.getVoiceCall().getAccessKeySecret())) {
                copy.getVoiceCall().setAccessKeySecret(maskSecret(copy.getVoiceCall().getAccessKeySecret()));
            }
            return copy;
        } catch (Exception e) {
            log.error("[消息通知配置] 配置密钥脱敏克隆失败，严禁返回未脱敏对象: {}", e.getMessage());
            throw new BusinessException("B0500", "通知配置安全脱敏处理失败，请稍后重试");
        }
    }

    private static boolean isMasked(String str) {
        return str != null && str.contains("****");
    }

    private static String maskSecret(String secret) {
        if (secret == null || secret.length() <= 4) return "******";
        return secret.substring(0, 2) + "****" + secret.substring(secret.length() - 2);
    }

    private static String trimOrEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    public static String escapeXml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static void drainStreamQuietly(InputStream is) {
        if (is == null) return;
        try (InputStream stream = is) {
            byte[] buf = new byte[512];
            int total = 0;
            int n;
            while (total < 4096 && (n = stream.read(buf)) > 0) {
                total += n;
            }
        } catch (Exception ignored) {
        }
    }

    private static String readStreamBounded(InputStream is, int maxBytes) throws IOException {
        if (is == null) return "";
        try (InputStream stream = is; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int total = 0;
            int n;
            while (total < maxBytes && (n = stream.read(buf, 0, Math.min(buf.length, maxBytes - total))) > 0) {
                bos.write(buf, 0, n);
                total += n;
            }
            return bos.toString(StandardCharsets.UTF_8);
        }
    }
}
