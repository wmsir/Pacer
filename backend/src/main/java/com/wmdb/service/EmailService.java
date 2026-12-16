package com.wmdb.service;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Year;
import java.util.Properties;

/**
 * 企业邮箱邮件发送服务（B22 / U3 / F7）
 * <p>
 * 使用可配置品牌白标（产品名称、公司名称、官网、客服邮箱），不再硬编码 fwpt.cn 或其他关联系统。
 * </p>
 */
@Slf4j
@Service
public class EmailService {

    @Value("${wmdb.mail.host:}")
    private String mailHost;

    @Value("${wmdb.mail.port:465}")
    private int mailPort;

    @Value("${wmdb.mail.username:}")
    private String mailUsername;

    @Value("${wmdb.mail.password:}")
    private String mailPassword;

    @Value("${wmdb.mail.sender-name:稳骥 Pacer 平台通知}")
    private String senderName;

    @Value("${wmdb.mail.enabled:true}")
    private boolean mailEnabled;

    @Value("${spring.profiles.active:prod}")
    private String activeProfile;

    @Autowired(required = false)
    private BrandingService brandingService;

    private boolean isDevEnvironment() {
        if (activeProfile == null) return false;
        for (String p : activeProfile.split(",")) {
            String t = p.trim();
            if ("dev".equalsIgnoreCase(t) || "local".equalsIgnoreCase(t)) {
                return true;
            }
        }
        return false;
    }

    public boolean isEmailConfigured() {
        return mailEnabled
                && mailHost != null && !mailHost.isBlank()
                && mailUsername != null && !mailUsername.isBlank()
                && mailPassword != null && !mailPassword.isBlank();
    }

    public boolean sendVerificationCode(String toEmail, String code) {
        if (!isEmailConfigured()) {
            if (isDevEnvironment()) {
                log.info("[EmailService DEV] SMTP 未完整配置，本地开发模拟输出验证码: to={}, code={}", toEmail, code);
                return true;
            }
            log.warn("[EmailService] SMTP 发件服务未配置（需设置 wmdb.mail.host / username / password），验证码邮件未发出");
            return false;
        }
        String productName = resolveProductName();
        String subject = "【" + productName + "】您的安全验证码";
        String htmlBody = buildVerificationHtmlTemplate(toEmail, code);
        return sendHtmlEmail(toEmail, subject, htmlBody);
    }

    public boolean sendHtmlEmail(String toEmail, String subject, String htmlBody) {
        if (toEmail == null || toEmail.isBlank()) {
            return false;
        }
        if (!isEmailConfigured()) {
            log.warn("[EmailService] SMTP 未配置或已禁用，跳过发信: to={}, subject={}", toEmail, subject);
            return false;
        }
        try {
            Properties props = new Properties();
            props.put("mail.smtp.host", mailHost.trim());
            props.put("mail.smtp.port", String.valueOf(mailPort));
            props.put("mail.smtp.auth", "true");
            if (mailPort == 465) {
                props.put("mail.smtp.ssl.enable", "true");
                props.put("mail.smtp.ssl.protocols", "TLSv1.2 TLSv1.3");
            } else {
                props.put("mail.smtp.starttls.enable", "true");
            }
            props.put("mail.smtp.connectiontimeout", "10000");
            props.put("mail.smtp.timeout", "15000");

            Session session = Session.getInstance(props, new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(mailUsername.trim(), mailPassword.trim());
                }
            });

            String displaySender = (senderName != null && !senderName.isBlank())
                    ? senderName.trim()
                    : (resolveProductName() + " 通知中心");

            MimeMessage message = new MimeMessage(session);
            message.setFrom(new InternetAddress(mailUsername.trim(), displaySender, StandardCharsets.UTF_8.name()));
            message.setRecipient(Message.RecipientType.TO, new InternetAddress(toEmail.trim()));
            message.setSubject(subject, StandardCharsets.UTF_8.name());
            message.setContent(htmlBody, "text/html;charset=UTF-8");

            Transport.send(message);
            log.info("[EmailService] 邮件已成功通过 {} 送达至 {}", mailUsername, toEmail);
            return true;
        } catch (Exception e) {
            log.error("[EmailService] 邮件发送失败 (to={}): {}", toEmail, e.getMessage());
            return false;
        }
    }

    private String resolveProductName() {
        return brandingService != null ? brandingService.getProductName() : "稳骥 Pacer";
    }

    private String buildVerificationHtmlTemplate(String toEmail, String code) {
        String productName = escapeHtml(resolveProductName());
        String companyName = escapeHtml(brandingService != null && brandingService.getBranding().getCompanyName() != null
                && !brandingService.getBranding().getCompanyName().isBlank()
                ? brandingService.getBranding().getCompanyName()
                : productName);
        String supportEmail = brandingService != null ? brandingService.getBranding().getSupportEmail() : "";
        String website = brandingService != null ? brandingService.getBranding().getWebsite() : "";

        StringBuilder footerExtra = new StringBuilder();
        if (supportEmail != null && !supportEmail.isBlank()) {
            String safeMail = escapeHtml(supportEmail);
            footerExtra.append("支持邮箱: <a href='mailto:").append(safeMail).append("' style='color:#0071e3; text-decoration:none;'>")
                    .append(safeMail).append("</a>");
        }
        if (website != null && !website.isBlank()) {
            String safeWeb = escapeHtml(website);
            if (footerExtra.length() > 0) footerExtra.append(" · ");
            footerExtra.append("官网: <a href='").append(safeWeb).append("' style='color:#0071e3; text-decoration:none;'>")
                    .append(safeWeb).append("</a>");
        }
        if (footerExtra.length() > 0) footerExtra.append(" · ");
        footerExtra.append("© ").append(Year.now().getValue()).append(" ").append(companyName);

        return "<!DOCTYPE html>"
                + "<html><head><meta charset='UTF-8'></head>"
                + "<body style='margin:0; padding:0; background-color:#f8fafc; font-family:-apple-system, BlinkMacSystemFont, \"PingFang SC\", \"Helvetica Neue\", sans-serif;'>"
                + "<div style='max-width:580px; margin:30px auto; background:#ffffff; border-radius:16px; overflow:hidden; box-shadow:0 10px 25px rgba(0,0,0,0.06); border:1px solid #e2e8f0;'>"
                + "  <div style='background:linear-gradient(135deg, #0f172a, #0071e3); padding:28px 32px; color:#ffffff;'>"
                + "    <div style='font-size:22px; font-weight:800; letter-spacing:0.5px;'>" + productName + "</div>"
                + "    <div style='font-size:13px; opacity:0.9; margin-top:6px;'>" + companyName + " · 账号安全验证</div>"
                + "  </div>"
                + "  <div style='padding:32px 32px 28px;'>"
                + "    <div style='font-size:16px; color:#1e293b; font-weight:600; margin-bottom:12px;'>您好：</div>"
                + "    <div style='font-size:14px; color:#475569; line-height:1.7; margin-bottom:24px;'>"
                + "      您正在使用邮箱 <strong style='color:#0f172a;'>" + escapeHtml(toEmail) + "</strong> 进行 <strong>" + productName + "</strong> 身份安全验证。"
                + "    </div>"
                + "    <div style='text-align:center; margin:28px 0;'>"
                + "      <div style='font-size:12px; color:#64748b; margin-bottom:8px; font-weight:600; text-transform:uppercase; letter-spacing:1px;'>一次性安全验证码</div>"
                + "      <span style='font-size:36px; font-weight:800; letter-spacing:8px; color:#0071e3; background:#eff6ff; padding:12px 32px; border-radius:12px; border:1px solid #bfdbfe; display:inline-block;'>" + escapeHtml(code) + "</span>"
                + "    </div>"
                + "    <div style='background:#f8fafc; border-radius:10px; padding:14px 18px; font-size:13px; color:#64748b; line-height:1.8; border-left:4px solid #0071e3;'>"
                + "      <div>• 验证码有效期为 <strong>5 分钟</strong>，请及时在页面中完成验证。</div>"
                + "      <div>• 如非您本人操作，请忽略此邮件，您的账号安全不会受到影响。</div>"
                + "      <div>• 请勿将验证码透露给任何人。</div>"
                + "    </div>"
                + "  </div>"
                + "  <div style='background:#f1f5f9; padding:18px 32px; font-size:12px; color:#94a3b8; text-align:center; line-height:1.6; border-top:1px solid #e2e8f0;'>"
                + "    此邮件由系统自动发送，请勿直接回复。<br>"
                + "    " + footerExtra
                + "  </div>"
                + "</div></body></html>";
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}
