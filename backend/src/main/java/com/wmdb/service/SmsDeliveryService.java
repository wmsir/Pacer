package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.NotificationConfigDTO;
import com.wmdb.security.OutboundUrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 真实云短信投递服务（B10）
 * <p>
 * 支持阿里云短信 (Dysmsapi HMAC-SHA1)、腾讯云短信 (SMS v3 TC3-HMAC-SHA256) 与自建 HTTP 短信网关；
 * 未配置真实服务商时明确拒绝在生产环境伪造“已发送”状态。
 * </p>
 */
@Slf4j
@Service
public class SmsDeliveryService {

    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int READ_TIMEOUT_MS = 6000;

    private final ObjectMapper objectMapper;
    private final OutboundUrlValidator outboundUrlValidator;
    private final NotificationConfigService notificationConfigService;

    @Value("${wmdb.sms.provider:none}")
    private String envProvider = "none";

    @Value("${wmdb.sms.sign-name:}")
    private String envSignName = "";

    @Value("${wmdb.sms.template-code:}")
    private String envTemplateCode = "";

    @Value("${wmdb.sms.aliyun.access-key-id:}")
    private String envAliyunAk = "";

    @Value("${wmdb.sms.aliyun.access-key-secret:}")
    private String envAliyunSk = "";

    @Value("${wmdb.sms.tencent.secret-id:}")
    private String envTencentSecretId = "";

    @Value("${wmdb.sms.tencent.secret-key:}")
    private String envTencentSecretKey = "";

    @Value("${wmdb.sms.tencent.sdk-app-id:}")
    private String envTencentSdkAppId = "";

    @Value("${wmdb.sms.tencent.region:ap-guangzhou}")
    private String envTencentRegion = "ap-guangzhou";

    @Value("${wmdb.sms.custom-endpoint:}")
    private String envCustomEndpoint = "";

    @Value("${wmdb.sms.custom-api-key:}")
    private String envCustomApiKey = "";

    public SmsDeliveryService(ObjectMapper objectMapper,
                              OutboundUrlValidator outboundUrlValidator,
                              @Autowired(required = false) NotificationConfigService notificationConfigService) {
        this.objectMapper = objectMapper;
        this.outboundUrlValidator = outboundUrlValidator;
        this.notificationConfigService = notificationConfigService;
    }

    /**
     * 判断系统是否已配置有效的真实短信服务商（供登录页和配置页决定是否展示短信能力）
     */
    public boolean isSmsConfigured() {
        EffectiveSmsConfig cfg = resolveEffectiveConfig();
        return cfg != null && cfg.isValid();
    }

    public String getConfiguredProvider() {
        EffectiveSmsConfig cfg = resolveEffectiveConfig();
        return (cfg != null && cfg.isValid()) ? cfg.provider : "NONE";
    }

    public SmsSendResult sendOtp(String phone, String code) {
        return sendTemplateSms(phone, null, Map.of("code", code));
    }

    public SmsSendResult sendTemplateSms(String phone, String overrideTemplateCode, Map<String, String> params) {
        if (!StringUtils.hasText(phone)) {
            return SmsSendResult.fail("接收手机号不能为空");
        }
        EffectiveSmsConfig cfg = resolveEffectiveConfig();
        if (cfg == null || !cfg.isValid()) {
            return SmsSendResult.fail("未配置有效的云短信服务商（请在「消息通知与告警 → 移动短信」或环境变量中配置阿里云/腾讯云短信）");
        }
        String tpl = StringUtils.hasText(overrideTemplateCode) ? overrideTemplateCode.trim() : cfg.templateCode;
        try {
            return switch (cfg.provider) {
                case "ALIYUN" -> sendViaAliyun(cfg, phone.trim(), tpl, params != null ? params : Collections.emptyMap());
                case "TENCENT" -> sendViaTencent(cfg, phone.trim(), tpl, params != null ? params : Collections.emptyMap());
                case "CUSTOM_HTTP", "HUAWEI" -> sendViaCustomHttp(cfg, phone.trim(), tpl, params != null ? params : Collections.emptyMap());
                default -> SmsSendResult.fail("不支持的短信服务商类型: " + cfg.provider);
            };
        } catch (BusinessException be) {
            return SmsSendResult.fail(be.getMessage());
        } catch (Exception e) {
            log.warn("[SmsDelivery] 发送短信异常 (provider={}): {}", cfg.provider, e.getMessage());
            return SmsSendResult.fail("短信服务商接口调用失败: " + e.getMessage());
        }
    }

    EffectiveSmsConfig resolveEffectiveConfig() {
        // 1. 优先读取管理员在线保存且启用的通知通道短信配置
        if (notificationConfigService != null) {
            NotificationConfigDTO raw = notificationConfigService.getRawConfig();
            if (raw != null && raw.getSms() != null && Boolean.TRUE.equals(raw.getSms().getEnabled())) {
                NotificationConfigDTO.SmsConfig s = raw.getSms();
                EffectiveSmsConfig cfg = new EffectiveSmsConfig();
                cfg.provider = s.getProvider() != null ? s.getProvider().trim().toUpperCase(Locale.ROOT) : "NONE";
                cfg.signName = safe(s.getSignName());
                cfg.templateCode = safe(s.getTemplateCode());
                cfg.aliyunAk = safe(s.getAliyunAccessKeyId());
                cfg.aliyunSk = safe(s.getAliyunAccessKeySecret());
                cfg.tencentSecretId = safe(s.getTencentSecretId());
                cfg.tencentSecretKey = safe(s.getTencentSecretKey());
                cfg.tencentSdkAppId = safe(s.getTencentSdkAppId());
                cfg.tencentRegion = StringUtils.hasText(s.getTencentRegion()) ? s.getTencentRegion().trim() : "ap-guangzhou";
                cfg.customEndpoint = safe(s.getCustomApiEndpoint());
                cfg.customApiKey = safe(s.getCustomApiKey());
                if (cfg.isValid()) {
                    return cfg;
                }
            }
        }
        // 2. 回退环境变量 wmdb.sms.* 配置
        if (envProvider != null && !envProvider.isBlank() && !"none".equalsIgnoreCase(envProvider.trim())) {
            EffectiveSmsConfig cfg = new EffectiveSmsConfig();
            cfg.provider = envProvider.trim().toUpperCase(Locale.ROOT);
            cfg.signName = safe(envSignName);
            cfg.templateCode = safe(envTemplateCode);
            cfg.aliyunAk = safe(envAliyunAk);
            cfg.aliyunSk = safe(envAliyunSk);
            cfg.tencentSecretId = safe(envTencentSecretId);
            cfg.tencentSecretKey = safe(envTencentSecretKey);
            cfg.tencentSdkAppId = safe(envTencentSdkAppId);
            cfg.tencentRegion = StringUtils.hasText(envTencentRegion) ? envTencentRegion.trim() : "ap-guangzhou";
            cfg.customEndpoint = safe(envCustomEndpoint);
            cfg.customApiKey = safe(envCustomApiKey);
            if (cfg.isValid()) {
                return cfg;
            }
        }
        return null;
    }

    /**
     * 阿里云 Dysmsapi SendSms (RPC 签名规范 HMAC-SHA1)
     */
    private SmsSendResult sendViaAliyun(EffectiveSmsConfig cfg, String phone, String templateCode, Map<String, String> params) throws Exception {
        String templateParamJson = objectMapper.writeValueAsString(params);
        TreeMap<String, String> queryParams = new TreeMap<>();
        queryParams.put("AccessKeyId", cfg.aliyunAk);
        queryParams.put("Action", "SendSms");
        queryParams.put("Format", "JSON");
        queryParams.put("PhoneNumbers", phone);
        queryParams.put("RegionId", "cn-hangzhou");
        queryParams.put("SignName", cfg.signName);
        queryParams.put("SignatureMethod", "HMAC-SHA1");
        queryParams.put("SignatureNonce", UUID.randomUUID().toString());
        queryParams.put("SignatureVersion", "1.0");
        queryParams.put("TemplateCode", templateCode);
        queryParams.put("TemplateParam", templateParamJson);

        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'");
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        queryParams.put("Timestamp", iso.format(new Date()));
        queryParams.put("Version", "2017-05-25");

        String canonicalizedQuery = buildAliyunCanonicalQuery(queryParams);
        String signature = signAliyunRpc("POST", canonicalizedQuery, cfg.aliyunSk);
        String formBody = "Signature=" + percentEncode(signature) + "&" + canonicalizedQuery;

        String endpoint = "https://dysmsapi.aliyuncs.com/";
        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        try (OutputStream os = conn.getOutputStream()) {
            os.write(formBody.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String resp = readBounded(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream(), 4096);
        conn.disconnect();

        if (code == 200 && resp.contains("\"Code\":\"OK\"")) {
            return SmsSendResult.ok("阿里云短信发送成功");
        }
        return SmsSendResult.fail("阿里云短信返回异常 (HTTP " + code + ")，请核对 AccessKey、短信签名与模板配置");
    }

    /**
     * 腾讯云短信 v3 SendSms (TC3-HMAC-SHA256)
     */
    private SmsSendResult sendViaTencent(EffectiveSmsConfig cfg, String phone, String templateCode, Map<String, String> params) throws Exception {
        String host = "sms.tencentcloudapi.com";
        String service = "sms";
        long timestamp = Instant.now().getEpochSecond();
        String date = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC).format(Instant.ofEpochSecond(timestamp));

        String formattedPhone = phone.startsWith("+") ? phone : "+86" + phone;
        List<String> paramValues = new ArrayList<>(params.values());
        Map<String, Object> bodyMap = new LinkedHashMap<>();
        bodyMap.put("PhoneNumberSet", List.of(formattedPhone));
        bodyMap.put("SmsSdkAppId", cfg.tencentSdkAppId);
        bodyMap.put("SignName", cfg.signName);
        bodyMap.put("TemplateId", templateCode);
        bodyMap.put("TemplateParamSet", paramValues);
        String payload = objectMapper.writeValueAsString(bodyMap);

        String authHeader = buildTencentTc3Authorization(cfg.tencentSecretId, cfg.tencentSecretKey, host, service, date, timestamp, payload);

        HttpURLConnection conn = (HttpURLConnection) new URL("https://" + host + "/").openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Host", host);
        conn.setRequestProperty("X-TC-Action", "SendSms");
        conn.setRequestProperty("X-TC-Version", "2021-01-11");
        conn.setRequestProperty("X-TC-Timestamp", String.valueOf(timestamp));
        conn.setRequestProperty("X-TC-Region", cfg.tencentRegion);
        conn.setRequestProperty("Authorization", authHeader);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String resp = readBounded(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream(), 4096);
        conn.disconnect();

        if (code == 200 && resp.contains("\"Code\":\"Ok\"") && !resp.contains("\"Error\":")) {
            return SmsSendResult.ok("腾讯云短信发送成功");
        }
        return SmsSendResult.fail("腾讯云短信返回异常 (HTTP " + code + ")，请核对 SecretId/SecretKey、SdkAppId 与模板 ID");
    }

    /**
     * 自建 HTTP / 华为云兼容短信网关
     */
    private SmsSendResult sendViaCustomHttp(EffectiveSmsConfig cfg, String phone, String templateCode, Map<String, String> params) throws Exception {
        outboundUrlValidator.validateOrThrow(cfg.customEndpoint);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("phone", phone);
        body.put("signName", cfg.signName);
        body.put("templateCode", templateCode);
        body.put("params", params);

        HttpURLConnection conn = (HttpURLConnection) new URL(cfg.customEndpoint).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        if (StringUtils.hasText(cfg.customApiKey)) {
            conn.setRequestProperty("Authorization", "Bearer " + cfg.customApiKey);
        }
        try (OutputStream os = conn.getOutputStream()) {
            os.write(objectMapper.writeValueAsString(body).getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        readBounded(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream(), 1024);
        conn.disconnect();
        if (code >= 200 && code < 300) {
            return SmsSendResult.ok("自定义短信网关投递成功");
        }
        return SmsSendResult.fail("自定义短信网关返回 HTTP " + code);
    }

    static String buildAliyunCanonicalQuery(TreeMap<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(percentEncode(entry.getKey())).append('=').append(percentEncode(entry.getValue()));
        }
        return sb.toString();
    }

    static String signAliyunRpc(String httpMethod, String canonicalizedQuery, String accessKeySecret) throws Exception {
        String stringToSign = httpMethod + "&%2F&" + percentEncode(canonicalizedQuery);
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec((accessKeySecret + "&").getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        return Base64.getEncoder().encodeToString(mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8)));
    }

    static String buildTencentTc3Authorization(String secretId, String secretKey, String host, String service,
                                               String date, long timestamp, String payload) throws Exception {
        String canonicalHeaders = "content-type:application/json; charset=utf-8\nhost:" + host + "\n";
        String signedHeaders = "content-type;host";
        String hashedPayload = sha256Hex(payload.getBytes(StandardCharsets.UTF_8));
        String canonicalRequest = "POST\n/\n\n" + canonicalHeaders + "\n" + signedHeaders + "\n" + hashedPayload;
        String credentialScope = date + "/" + service + "/tc3_request";
        String stringToSign = "TC3-HMAC-SHA256\n" + timestamp + "\n" + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] secretDate = hmacSha256(("TC3" + secretKey).getBytes(StandardCharsets.UTF_8), date);
        byte[] secretService = hmacSha256(secretDate, service);
        byte[] secretSigning = hmacSha256(secretService, "tc3_request");
        String signature = bytesToHex(hmacSha256(secretSigning, stringToSign));

        return "TC3-HMAC-SHA256 Credential=" + secretId + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;
    }

    private static byte[] hmacSha256(byte[] key, String msg) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(msg.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return bytesToHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String percentEncode(String value) {
        if (value == null) return "";
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }

    private static String readBounded(InputStream is, int maxBytes) throws IOException {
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

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    static class EffectiveSmsConfig {
        String provider;
        String signName;
        String templateCode;
        String aliyunAk;
        String aliyunSk;
        String tencentSecretId;
        String tencentSecretKey;
        String tencentSdkAppId;
        String tencentRegion;
        String customEndpoint;
        String customApiKey;

        boolean isValid() {
            if (!StringUtils.hasText(provider) || "NONE".equalsIgnoreCase(provider)) return false;
            return switch (provider) {
                case "ALIYUN" -> StringUtils.hasText(aliyunAk) && StringUtils.hasText(aliyunSk)
                        && StringUtils.hasText(signName) && StringUtils.hasText(templateCode);
                case "TENCENT" -> StringUtils.hasText(tencentSecretId) && StringUtils.hasText(tencentSecretKey)
                        && StringUtils.hasText(tencentSdkAppId) && StringUtils.hasText(signName) && StringUtils.hasText(templateCode);
                case "CUSTOM_HTTP", "HUAWEI" -> StringUtils.hasText(customEndpoint);
                default -> false;
            };
        }
    }

    public record SmsSendResult(boolean success, String message) {
        public static SmsSendResult ok(String message) {
            return new SmsSendResult(true, message);
        }

        public static SmsSendResult fail(String message) {
            return new SmsSendResult(false, message);
        }
    }
}
