package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.ExportArchiveSecurityMapper;
import com.wmdb.model.DataExportTask;
import com.wmdb.model.ExportArchiveSecurity;
import com.wmdb.model.NotificationConfigDTO;
import com.wmdb.model.SysUser;
import com.wmdb.security.BlindWatermarkCodec;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.model.ZipParameters;
import net.lingala.zip4j.model.enums.AesKeyStrength;
import net.lingala.zip4j.model.enums.CompressionLevel;
import net.lingala.zip4j.model.enums.CompressionMethod;
import net.lingala.zip4j.model.enums.EncryptionMethod;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;

/**
 * 加密导出压缩包封装与带外解压密码安全分发服务（P2）
 * <p>
 * 1. 使用高强度 AES-256 加密将临时明文 CSV 封装为 {@code pacer_export_<id>.zip}，并覆写粉碎临时明文文件；
 * 2. 随机生成 16 位高熵密码，仅通过带外个人通道（企业微信直推 -> 个人邮箱 -> 群通知提示）发送给申请人，
 *    绝不将明文密码返回至 Web API 响应体、不写入数据库明文字段、不打印至日志；
 * 3. 数据库 {@code export_archive_security} 仅保存密码 SHA-256 摘要、投递通道、脱敏目标与盲水印指纹。
 * </p>
 */
@Slf4j
@Service
public class ExportArchiveCryptoService {

    public static final String FORMAT_ENCRYPTED_ZIP = "ENCRYPTED_ZIP";
    public static final String CHANNEL_WECOM = "WECOM";
    public static final String CHANNEL_EMAIL = "EMAIL";
    public static final String CHANNEL_DINGTALK_NOTICE = "DINGTALK_NOTICE";
    public static final String CHANNEL_FEISHU_NOTICE = "FEISHU_NOTICE";
    public static final String CHANNEL_WEBHOOK_NOTICE = "WEBHOOK_NOTICE";
    public static final String CHANNEL_NONE = "NONE";

    public static final String STATUS_DELIVERED = "DELIVERED";
    public static final String STATUS_FALLBACK_NOTICE = "FALLBACK_NOTICE";
    public static final String STATUS_PENDING_MANUAL = "PENDING_MANUAL";

    private static final String UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String LOWER = "abcdefghijkmnopqrstuvwxyz";
    private static final String DIGITS = "23456789";
    private static final String SYMBOLS = "!@#$%^*_-+=?";
    private static final String ALL_CHARS = UPPER + LOWER + DIGITS + SYMBOLS;
    private static final int PASSWORD_LENGTH = 16;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final ExportArchiveSecurityMapper securityMapper;
    private final NotificationService notificationService;
    private final NotificationConfigService notificationConfigService;
    private final EmailService emailService;
    private final AuditChainService auditChainService;
    private final BrandingService brandingService;

    @Value("${wmdb.export.encrypt-archive:true}")
    private boolean encryptArchiveEnabled = true;

    @Autowired
    public ExportArchiveCryptoService(
            ExportArchiveSecurityMapper securityMapper,
            @Autowired(required = false) NotificationService notificationService,
            @Autowired(required = false) NotificationConfigService notificationConfigService,
            @Autowired(required = false) EmailService emailService,
            @Autowired(required = false) AuditChainService auditChainService,
            @Autowired(required = false) BrandingService brandingService) {
        this.securityMapper = securityMapper;
        this.notificationService = notificationService;
        this.notificationConfigService = notificationConfigService;
        this.emailService = emailService;
        this.auditChainService = auditChainService;
        this.brandingService = brandingService;
    }

    public boolean isEncryptArchiveEnabled() {
        return encryptArchiveEnabled;
    }

    public void setEncryptArchiveEnabled(boolean encryptArchiveEnabled) {
        this.encryptArchiveEnabled = encryptArchiveEnabled;
    }

    /**
     * 将导出的明文 CSV 封装为 AES-256 加密 ZIP、安全删除明文 CSV，并将解压密码经带外通道发送给申请人。
     */
    public ArchiveResult packageAndDeliverPassword(DataExportTask task, Path plainCsvFile, SysUser applicant) {
        return packageAndDeliverPassword(task, plainCsvFile, applicant, null);
    }

    /**
     * 支持传入导出 CSV 时已生成的盲水印指纹，确保文件内盲水印与安全台账指纹完全一致。
     */
    public ArchiveResult packageAndDeliverPassword(DataExportTask task, Path plainCsvFile,
                                                   SysUser applicant, String existingWatermarkFingerprint) {
        if (task == null || task.getId() == null) {
            throw new BusinessException("A0400", "导出工单信息不完整，无法执行加密打包");
        }
        if (plainCsvFile == null || !Files.isRegularFile(plainCsvFile)) {
            throw new BusinessException("A0404", "待加密的临时导出文件不存在");
        }

        String tenantId = resolveTenant(task);
        String applicantUsername = resolveApplicantUsername(task, applicant);
        String watermarkFingerprint = (existingWatermarkFingerprint != null && !existingWatermarkFingerprint.isBlank())
                ? existingWatermarkFingerprint.trim()
                : BlindWatermarkCodec.fingerprint(applicantUsername, tenantId, Instant.now().getEpochSecond(), "export_" + task.getId());

        String zipFileName = "pacer_export_" + task.getId() + ".zip";
        String innerCsvName = "pacer_export_" + task.getId() + ".csv";
        Path parentDir = plainCsvFile.toAbsolutePath().getParent();
        Path zipPath = parentDir != null ? parentDir.resolve(zipFileName) : Paths.get(zipFileName);

        String strongPassword = generateStrongPassword();
        String passwordSha256 = sha256Hex(strongPassword);

        try {
            createEncryptedZip(plainCsvFile, zipPath, innerCsvName, strongPassword);
        } catch (Exception e) {
            log.error("[ExportCrypto] 加密导出工单 #{} 压缩包失败: {}", task.getId(), e.getMessage());
            try {
                Files.deleteIfExists(zipPath);
            } catch (Exception ignored) {
            }
            throw new BusinessException("B0500", "导出结果加密封装失败，请稍后重试或联系管理员");
        }

        // 加密包生成成功后立即安全覆写并删除明文 CSV
        secureDeleteFile(plainCsvFile);

        long zipSizeBytes;
        try {
            zipSizeBytes = Files.size(zipPath);
        } catch (IOException e) {
            zipSizeBytes = 0L;
        }

        DeliveryOutcome delivery = dispatchPasswordOutOfBand(task, applicant, applicantUsername, strongPassword, watermarkFingerprint);

        ExportArchiveSecurity record = upsertSecurityRecord(
                tenantId, task.getId(), applicantUsername, passwordSha256,
                delivery.channel, delivery.maskedTarget, delivery.status, watermarkFingerprint);

        recordAuditTrail(task, applicantUsername, delivery, watermarkFingerprint, passwordSha256);

        log.info("[ExportCrypto] 导出工单 #{} 已完成 AES-256 加密封装: file={}, bytes={}, channel={}, status={}, wm={}",
                task.getId(), zipFileName, zipSizeBytes, delivery.channel, delivery.status, watermarkFingerprint);

        return ArchiveResult.builder()
                .zipPath(zipPath.toAbsolutePath().normalize())
                .fileName(zipFileName)
                .fileSizeBytes(zipSizeBytes)
                .archiveFormat(FORMAT_ENCRYPTED_ZIP)
                .passwordSha256(passwordSha256)
                .deliveryChannel(delivery.channel)
                .deliveryTarget(delivery.maskedTarget)
                .deliveryStatus(delivery.status)
                .watermarkFingerprint(watermarkFingerprint)
                .securityRecordId(record != null ? record.getId() : null)
                .build();
    }

    /**
     * 查询指定导出工单的安全封装与密码带外投递记录（不含任何明文密码）。
     */
    public Optional<ExportArchiveSecurity> getSecurityRecord(Long exportTaskId) {
        if (exportTaskId == null) {
            return Optional.empty();
        }
        ExportArchiveSecurity rec = securityMapper.selectOne(
                new QueryWrapper<ExportArchiveSecurity>()
                        .eq("export_task_id", exportTaskId)
                        .last("LIMIT 1")
        );
        return Optional.ofNullable(rec);
    }

    /**
     * 使用 AES-256 对指定明文文件创建加密 ZIP 归档。
     */
    public void createEncryptedZip(Path plainFile, Path targetZipFile, String entryFileName, String password) throws IOException {
        if (plainFile == null || !Files.isRegularFile(plainFile)) {
            throw new IOException("Source plaintext file does not exist");
        }
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("Archive encryption password must not be empty");
        }
        if (targetZipFile.getParent() != null) {
            Files.createDirectories(targetZipFile.getParent());
        }
        Files.deleteIfExists(targetZipFile);

        ZipParameters params = new ZipParameters();
        params.setCompressionMethod(CompressionMethod.DEFLATE);
        params.setCompressionLevel(CompressionLevel.NORMAL);
        params.setEncryptFiles(true);
        params.setEncryptionMethod(EncryptionMethod.AES);
        params.setAesKeyStrength(AesKeyStrength.KEY_STRENGTH_256);
        if (entryFileName != null && !entryFileName.isBlank()) {
            params.setFileNameInZip(entryFileName.trim());
        }

        try (ZipFile zipFile = new ZipFile(targetZipFile.toFile(), password.toCharArray())) {
            zipFile.addFile(plainFile.toFile(), params);
        }
    }

    /**
     * 生成 16 位高强度随机解压密码（包含大小写字母、数字与安全符号，避免易混淆字符及标记破坏字符）。
     */
    public static String generateStrongPassword() {
        char[] pwd = new char[PASSWORD_LENGTH];
        int idx = 0;
        pwd[idx++] = UPPER.charAt(SECURE_RANDOM.nextInt(UPPER.length()));
        pwd[idx++] = UPPER.charAt(SECURE_RANDOM.nextInt(UPPER.length()));
        pwd[idx++] = LOWER.charAt(SECURE_RANDOM.nextInt(LOWER.length()));
        pwd[idx++] = LOWER.charAt(SECURE_RANDOM.nextInt(LOWER.length()));
        pwd[idx++] = DIGITS.charAt(SECURE_RANDOM.nextInt(DIGITS.length()));
        pwd[idx++] = DIGITS.charAt(SECURE_RANDOM.nextInt(DIGITS.length()));
        pwd[idx++] = SYMBOLS.charAt(SECURE_RANDOM.nextInt(SYMBOLS.length()));
        pwd[idx++] = SYMBOLS.charAt(SECURE_RANDOM.nextInt(SYMBOLS.length()));
        while (idx < PASSWORD_LENGTH) {
            pwd[idx++] = ALL_CHARS.charAt(SECURE_RANDOM.nextInt(ALL_CHARS.length()));
        }
        // Fisher-Yates 随机洗牌
        for (int i = pwd.length - 1; i > 0; i--) {
            int j = SECURE_RANDOM.nextInt(i + 1);
            char tmp = pwd[i];
            pwd[i] = pwd[j];
            pwd[j] = tmp;
        }
        return new String(pwd);
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input != null ? input : "").getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private DeliveryOutcome dispatchPasswordOutOfBand(DataExportTask task, SysUser applicant,
                                                      String applicantUsername, String password,
                                                      String watermarkFingerprint) {
        String brand = brandingService != null ? brandingService.getProductName() : "稳骥 Pacer";
        String targetDesc = safeText(task.getInstanceName(), "数据库实例") + " / " + safeText(task.getDbName(), "默认库");

        // 1. 优先通过企业微信个人直达通道发送解压密码（仅个人 ERP，严禁发往公共群）
        if (notificationService != null && isWecomDirectAvailable()) {
            String erp = resolveWecomErp(applicant, applicantUsername);
            if (erp != null && !erp.isBlank()) {
                try {
                    String msg = "### 【" + brand + "】数据导出加密包解压口令\n"
                            + "> **导出工单**：#" + task.getId() + "\n"
                            + "> **数据来源**：`" + targetDesc + "`\n"
                            + "> **盲水印指纹**：`" + watermarkFingerprint + "`\n"
                            + "> **一次性解压密码**：`" + password + "`\n"
                            + "> **安全提示**：此口令仅通过个人私信独立送达，导出压缩包 24 小时后自动销毁，请勿转发他人。";
                    NotificationService.PushResult pushResult = notificationService.sendMessage(erp, msg);
                    if (pushResult != null && pushResult.isSuccess()) {
                        String deliveredErp = (pushResult.getErp() != null && !pushResult.getErp().isBlank())
                                ? pushResult.getErp() : erp;
                        return new DeliveryOutcome(CHANNEL_WECOM, maskIdentifier(deliveredErp), STATUS_DELIVERED);
                    }
                } catch (Exception ex) {
                    log.warn("[ExportCrypto] 企业微信带外下发密码失败（尝试降级至邮箱）: taskId={}, err={}",
                            task.getId(), ex.getMessage());
                }
            }
        }

        // 2. 次选通过个人邮箱发送 AES-256 解压密码
        if (emailService != null && emailService.isEmailConfigured()
                && applicant != null && applicant.getEmail() != null && applicant.getEmail().contains("@")) {
            String email = applicant.getEmail().trim();
            try {
                String subject = "【" + brand + "】导出工单 #" + task.getId() + " 加密压缩包解压密码";
                String html = buildPasswordEmailHtml(brand, task, targetDesc, password, watermarkFingerprint);
                if (emailService.sendHtmlEmail(email, subject, html)) {
                    return new DeliveryOutcome(CHANNEL_EMAIL, maskEmail(email), STATUS_DELIVERED);
                }
            } catch (Exception ex) {
                log.warn("[ExportCrypto] 邮箱带外下发密码失败（尝试降级通知提示）: taskId={}, err={}",
                        task.getId(), ex.getMessage());
            }
        }

        // 3. 群机器人兜底仅发送脱敏通知提示（严禁向公开群组广播明文解压密码！）
        if (notificationConfigService != null) {
            try {
                NotificationConfigDTO cfg = notificationConfigService.getRawConfig();
                if (cfg != null) {
                    String title = "【" + brand + "】加密导出工单 #" + task.getId() + " 已生成（待补配个人接收通道）";
                    String notice = "### 加密导出归档完成提示\n"
                            + "> **导出工单**：#" + task.getId() + "\n"
                            + "> **申请人**：`" + applicantUsername + "`\n"
                            + "> **数据来源**：`" + targetDesc + "`\n"
                            + "> **盲水印指纹**：`" + watermarkFingerprint + "`\n"
                            + "> **安全说明**：由于个人企业微信与邮箱带外通道未就绪，出于安全合规要求本通知不含明文密码；请配置个人接收通道后重新申请导出。";
                    if (cfg.getDingtalk() != null && Boolean.TRUE.equals(cfg.getDingtalk().getEnabled())
                            && hasText(cfg.getDingtalk().getWebhookUrl())) {
                        notificationConfigService.sendDingtalkMessage(title, notice);
                        return new DeliveryOutcome(CHANNEL_DINGTALK_NOTICE, "dingtalk_notice", STATUS_FALLBACK_NOTICE);
                    }
                    if (cfg.getFeishu() != null && Boolean.TRUE.equals(cfg.getFeishu().getEnabled())
                            && hasText(cfg.getFeishu().getWebhookUrl())) {
                        notificationConfigService.sendFeishuMessage(title, notice, "AUDITING", task.getId());
                        return new DeliveryOutcome(CHANNEL_FEISHU_NOTICE, "feishu_notice", STATUS_FALLBACK_NOTICE);
                    }
                    if (cfg.getGenericWebhook() != null && Boolean.TRUE.equals(cfg.getGenericWebhook().getEnabled())
                            && hasText(cfg.getGenericWebhook().getUrl())) {
                        boolean ok = notificationConfigService.sendGenericWebhook("EXPORT_ARCHIVE_NOTICE", title, notice, task.getId());
                        if (ok) {
                            return new DeliveryOutcome(CHANNEL_WEBHOOK_NOTICE, "webhook_notice", STATUS_FALLBACK_NOTICE);
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("[ExportCrypto] 降级通知发送异常: taskId={}, err={}", task.getId(), ex.getMessage());
            }
        }

        log.warn("[ExportCrypto] 导出工单 #{} 未找到可用的个人带外密码分发通道（未配置企业微信个人直推或个人邮箱）", task.getId());
        return new DeliveryOutcome(CHANNEL_NONE, maskIdentifier(applicantUsername), STATUS_PENDING_MANUAL);
    }

    private boolean isWecomDirectAvailable() {
        if (notificationConfigService == null) {
            return true;
        }
        try {
            NotificationConfigDTO cfg = notificationConfigService.getRawConfig();
            if (cfg == null || cfg.getWechat() == null) {
                return true;
            }
            return Boolean.TRUE.equals(cfg.getWechat().getEnabled());
        } catch (Exception ignored) {
            return true;
        }
    }

    private ExportArchiveSecurity upsertSecurityRecord(String tenantId, Long exportTaskId, String applicantUsername,
                                                       String passwordSha256, String channel, String target,
                                                       String status, String watermarkFingerprint) {
        if (securityMapper == null) {
            return null;
        }
        ExportArchiveSecurity existing = securityMapper.selectOne(
                new QueryWrapper<ExportArchiveSecurity>()
                        .eq("export_task_id", exportTaskId)
                        .last("LIMIT 1")
        );
        Date now = new Date();
        if (existing != null) {
            existing.setTenantId(tenantId);
            existing.setApplicantUsername(applicantUsername);
            existing.setArchiveFormat(FORMAT_ENCRYPTED_ZIP);
            existing.setPasswordSha256(passwordSha256);
            existing.setDeliveryChannel(channel);
            existing.setDeliveryTarget(target);
            existing.setDeliveryStatus(status);
            existing.setWatermarkFingerprint(watermarkFingerprint);
            existing.setCreatedAt(now);
            securityMapper.updateById(existing);
            return existing;
        }

        ExportArchiveSecurity entity = ExportArchiveSecurity.builder()
                .tenantId(tenantId)
                .exportTaskId(exportTaskId)
                .applicantUsername(applicantUsername)
                .archiveFormat(FORMAT_ENCRYPTED_ZIP)
                .passwordSha256(passwordSha256)
                .deliveryChannel(channel)
                .deliveryTarget(target)
                .deliveryStatus(status)
                .watermarkFingerprint(watermarkFingerprint)
                .createdAt(now)
                .build();
        securityMapper.insert(entity);
        return entity;
    }

    private void recordAuditTrail(DataExportTask task, String applicantUsername, DeliveryOutcome delivery,
                                  String watermarkFingerprint, String passwordSha256) {
        if (auditChainService == null) {
            return;
        }
        try {
            String summary = "EXPORT_ARCHIVE_ENCRYPTED taskId=" + task.getId()
                    + " format=" + FORMAT_ENCRYPTED_ZIP
                    + " channel=" + delivery.channel
                    + " status=" + delivery.status
                    + " wm=" + watermarkFingerprint
                    + " pwdHashPrefix=" + (passwordSha256.length() >= 12 ? passwordSha256.substring(0, 12) : passwordSha256);
            auditChainService.appendAuditLog(task.getId(), applicantUsername, summary, 0L, "EXPORT_ENCRYPTED", null);
        } catch (Exception ex) {
            log.warn("[ExportCrypto] 写入加密导出审计日志失败: taskId={}, err={}", task.getId(), ex.getMessage());
        }
    }

    private void secureDeleteFile(Path file) {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            long size = Files.size(file);
            if (size > 0L) {
                byte[] zeros = new byte[(int) Math.min(65_536L, size)];
                try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
                    long remaining = size;
                    while (remaining > 0L) {
                        int chunk = (int) Math.min(zeros.length, remaining);
                        ByteBuffer buf = ByteBuffer.wrap(zeros, 0, chunk);
                        while (buf.hasRemaining()) {
                            ch.write(buf);
                        }
                        remaining -= chunk;
                    }
                    ch.force(true);
                }
            }
        } catch (Exception ex) {
            log.debug("[ExportCrypto] 安全覆写临时明文文件失败（将继续删除）: {}", ex.getMessage());
        } finally {
            try {
                Files.deleteIfExists(file);
            } catch (Exception ex) {
                log.warn("[ExportCrypto] 删除临时明文 CSV 失败: file={}, err={}", file.getFileName(), ex.getMessage());
            }
        }
    }

    private static String buildPasswordEmailHtml(String brand, DataExportTask task, String targetDesc,
                                                 String password, String watermarkFingerprint) {
        return "<!DOCTYPE html><html><head><meta charset='UTF-8'></head>"
                + "<body style='margin:0;padding:0;background:#f8fafc;font-family:-apple-system,BlinkMacSystemFont,\"PingFang SC\",sans-serif;'>"
                + "<div style='max-width:580px;margin:28px auto;background:#ffffff;border-radius:14px;border:1px solid #e2e8f0;overflow:hidden;'>"
                + "  <div style='background:#0f172a;padding:24px 28px;color:#ffffff;'>"
                + "    <div style='font-size:20px;font-weight:700;'>" + escapeHtml(brand) + "</div>"
                + "    <div style='font-size:13px;opacity:0.85;margin-top:4px;'>受控数据导出 · 带外安全密码分发</div>"
                + "  </div>"
                + "  <div style='padding:28px;'>"
                + "    <p style='margin:0 0 14px;font-size:15px;color:#1e293b;'>您的导出工单 <strong>#" + task.getId()
                + "</strong> 已完成 AES-256 加密封装，请凭下方独立密码解压下载的压缩包：</p>"
                + "    <div style='text-align:center;margin:22px 0;padding:16px;background:#eff6ff;border:1px solid #bfdbfe;border-radius:10px;'>"
                + "      <div style='font-size:12px;color:#64748b;margin-bottom:6px;'>一次性加密压缩包解压密码</div>"
                + "      <code style='font-size:22px;font-weight:700;letter-spacing:2px;color:#1d4ed8;'>" + escapeHtml(password) + "</code>"
                + "    </div>"
                + "    <div style='font-size:13px;color:#475569;line-height:1.8;background:#f8fafc;padding:14px 16px;border-radius:8px;'>"
                + "      <div>• 数据来源：<strong>" + escapeHtml(targetDesc) + "</strong></div>"
                + "      <div>• 盲水印溯源指纹：<code>" + escapeHtml(watermarkFingerprint) + "</code></div>"
                + "      <div>• 文件有效期：24 小时（到期后系统自动销毁）</div>"
                + "      <div>• 请妥善保管解压密码与导出数据，严禁违规外传。</div>"
                + "    </div>"
                + "  </div>"
                + "</div></body></html>";
    }

    private static String resolveWecomErp(SysUser applicant, String fallbackUsername) {
        if (applicant != null) {
            if (hasText(applicant.getWorkWechat())) return applicant.getWorkWechat().trim();
            if (hasText(applicant.getJobNo())) return applicant.getJobNo().trim();
            if (hasText(applicant.getUsername())) return applicant.getUsername().trim();
        }
        return fallbackUsername;
    }

    private static String resolveApplicantUsername(DataExportTask task, SysUser applicant) {
        if (applicant != null && hasText(applicant.getUsername())) {
            return applicant.getUsername().trim();
        }
        if (task != null && hasText(task.getApplicantUsername())) {
            return task.getApplicantUsername().trim();
        }
        return "unknown";
    }

    private static String resolveTenant(DataExportTask task) {
        if (task != null && hasText(task.getTenantId())) {
            return task.getTenantId().trim();
        }
        String t = TenantContextHolder.getTenantId();
        return (t == null || t.isBlank() || "public".equalsIgnoreCase(t)) ? "1" : t.trim();
    }

    private static String maskEmail(String email) {
        if (email == null || !email.contains("@")) return maskIdentifier(email);
        int at = email.indexOf('@');
        String prefix = email.substring(0, at);
        String domain = email.substring(at);
        if (prefix.length() <= 2) {
            return prefix.charAt(0) + "***" + domain;
        }
        return prefix.charAt(0) + "***" + prefix.charAt(prefix.length() - 1) + domain;
    }

    private static String maskIdentifier(String raw) {
        if (raw == null || raw.isBlank()) return "-";
        String s = raw.trim();
        if (s.length() <= 2) return s.charAt(0) + "*";
        if (s.length() <= 4) return s.charAt(0) + "**" + s.charAt(s.length() - 1);
        return s.substring(0, 2) + "***" + s.substring(s.length() - 2);
    }

    private static String safeText(String val, String fallback) {
        return hasText(val) ? val.trim() : fallback;
    }

    private static boolean hasText(String val) {
        return val != null && !val.trim().isEmpty();
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static final class DeliveryOutcome {
        final String channel;
        final String maskedTarget;
        final String status;

        DeliveryOutcome(String channel, String maskedTarget, String status) {
            this.channel = channel;
            this.maskedTarget = maskedTarget;
            this.status = status;
        }
    }

    /**
     * 加密归档结果（严格不包含明文解压密码，可安全返回给上层业务或展示元数据）
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ArchiveResult {
        private Path zipPath;
        private String fileName;
        private long fileSizeBytes;
        private String archiveFormat;
        private String passwordSha256;
        private String deliveryChannel;
        private String deliveryTarget;
        private String deliveryStatus;
        private String watermarkFingerprint;
        private Long securityRecordId;
    }
}
