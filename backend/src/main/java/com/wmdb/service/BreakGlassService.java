package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.BreakGlassRecordMapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.BreakGlassRecord;
import com.wmdb.model.DbInstance;
import com.wmdb.model.NotificationConfigDTO;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * 双人应急破窗通道服务（封网/故障紧急豁免 + 双人协同确认 + 24 小时强制事后补审）
 * <p>
 * 1. 申请阶段：强制校验第二复核人与申请人不同、验证申请人 2FA（若已启用），生成 6 位单次有效确认码（仅以加盐 SHA-256 摘要落库）；
 * 2. 确认激活阶段：强制校验登录人为指定第二复核人、常量时间校验确认码与 2FA，激活有时效的破窗豁免窗口，全通道广播高危安全告警并写入防篡改审计链；
 * 3. 事后强制补审阶段：强制要求补审人与申请人分离，记录根因与复核结论并归档防篡改审计链；定时巡检将超 24 小时未补审记录自动标记 OVERDUE 并升级告警。
 * </p>
 */
@Slf4j
@Service
public class BreakGlassService {

    public static final int DEFAULT_DURATION_MINUTES = 30;
    public static final int MIN_DURATION_MINUTES = 5;
    public static final int MAX_DURATION_MINUTES = 240;
    private static final long CONFIRM_WINDOW_MILLIS = 30L * 60_000L;
    private static final long POST_REVIEW_DEADLINE_MILLIS = 24L * 3600_000L;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Set<String> CO_APPROVER_ROLES = Set.of(
            "ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "DBA", "DEV_LEAD", "LEAD", "AUDITOR", "AUDIT_ADMIN"
    );
    private static final Set<String> FULL_VISIBILITY_ROLES = Set.of(
            "ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "DBA", "AUDITOR", "AUDIT_ADMIN"
    );

    private final BreakGlassRecordMapper breakGlassRecordMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final SysUserMapper sysUserMapper;

    @Autowired(required = false)
    private DbInstanceService dbInstanceService;

    @Autowired(required = false)
    private UserDisplayNameService userDisplayNameService;

    @Autowired(required = false)
    private TotpService totpService;

    @Autowired(required = false)
    private NotificationConfigService notificationConfigService;

    @Autowired(required = false)
    private ImInteractiveCardService imInteractiveCardService;

    @Autowired(required = false)
    private RealtimeEventBus realtimeEventBus;

    @Autowired(required = false)
    private AuditChainService auditChainService;

    public BreakGlassService(BreakGlassRecordMapper breakGlassRecordMapper,
                             DbInstanceMapper dbInstanceMapper,
                             SysUserMapper sysUserMapper) {
        this.breakGlassRecordMapper = breakGlassRecordMapper;
        this.dbInstanceMapper = dbInstanceMapper;
        this.sysUserMapper = sysUserMapper;
    }

    // 便于单元测试按需注入可选依赖
    public void setDbInstanceService(DbInstanceService dbInstanceService) {
        this.dbInstanceService = dbInstanceService;
    }

    public void setUserDisplayNameService(UserDisplayNameService userDisplayNameService) {
        this.userDisplayNameService = userDisplayNameService;
    }

    public void setTotpService(TotpService totpService) {
        this.totpService = totpService;
    }

    public void setNotificationConfigService(NotificationConfigService notificationConfigService) {
        this.notificationConfigService = notificationConfigService;
    }

    public void setImInteractiveCardService(ImInteractiveCardService imInteractiveCardService) {
        this.imInteractiveCardService = imInteractiveCardService;
    }

    public void setRealtimeEventBus(RealtimeEventBus realtimeEventBus) {
        this.realtimeEventBus = realtimeEventBus;
    }

    public void setAuditChainService(AuditChainService auditChainService) {
        this.auditChainService = auditChainService;
    }

    /**
     * 1. 发起应急破窗申请（生成 6 位一次性确认码，摘要存储）
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> requestBreakGlass(SysUser applicant, Long instanceId, String dbName,
                                                 String incidentNo, String reason, String coApproverUsername,
                                                 String applicantTotpCode, Integer durationMinutes) {
        if (applicant == null || !StringUtils.hasText(applicant.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定应急破窗目标数据库实例");
        }
        if (!StringUtils.hasText(incidentNo)) {
            throw new BusinessException("A0400", "必须填写关联故障单号 / 应急事件编号");
        }
        if (!StringUtils.hasText(reason)) {
            throw new BusinessException("A0400", "必须填写明确的封网抢修原因说明");
        }
        if (!StringUtils.hasText(coApproverUsername)) {
            throw new BusinessException("A0400", "双人破窗必须指定第二联合复核人账号");
        }

        String applicantUser = applicant.getUsername().trim();
        String coUser = coApproverUsername.trim();
        if (applicantUser.equalsIgnoreCase(coUser)) {
            throw new BusinessException("A0400", "双人破窗合规校验失败：第二复核人不能与申请人相同，严禁单人自审破窗");
        }

        SysUser coApprover = sysUserMapper.selectOne(
                new QueryWrapper<SysUser>().eq("username", coUser).last("LIMIT 1"));
        if (coApprover == null) {
            throw new BusinessException("A0404", "指定的第二复核人账号不存在：" + coUser);
        }
        if (coApprover.getStatus() != null && coApprover.getStatus() == 0) {
            throw new BusinessException("A0400", "指定的第二复核人账号已被禁用，请更换其他授权人员");
        }
        if (!hasAnyRole(coApprover, CO_APPROVER_ROLES)) {
            throw new BusinessException("A0403", "指定的第二复核人不具备管理员、DBA、开发组长或审计授权角色");
        }

        DbInstance instance = (dbInstanceService != null)
                ? dbInstanceService.requireInstanceAccess(instanceId, applicant)
                : dbInstanceMapper.selectById(instanceId);
        if (instance == null) {
            throw new BusinessException("A0404", "目标数据库实例不存在: #" + instanceId);
        }

        String safeDbName = StringUtils.hasText(dbName) ? JdbcUrlSecurityValidator.validateDbName(dbName) : "";

        // 若申请人已开启 2FA，则必须完成动态口令核验
        if (totpService != null && totpService.isTotpEnabled(applicant)) {
            if (!totpService.verifyUserCode(applicant, applicantTotpCode)) {
                throw new BusinessException("A0403", "申请人双因素动态口令 (2FA) 校验失败，无法发起应急破窗申请");
            }
        }

        int safeDuration = normalizeDuration(durationMinutes);
        String confirmCode = String.format("%06d", SECURE_RANDOM.nextInt(1_000_000));
        String tenantId = currentTenant();
        String codeHash = hashConfirmCode(tenantId, applicantUser, coApprover.getUsername().trim(), confirmCode);

        Date now = new Date();
        // PENDING_CONFIRM 阶段用 expiresAt - createdAt 保存申请的豁免时长，确认激活时重置为 confirmNow + duration
        Date requestedExpiry = new Date(now.getTime() + safeDuration * 60_000L);
        Date postReviewDue = new Date(now.getTime() + POST_REVIEW_DEADLINE_MILLIS);

        BreakGlassRecord record = BreakGlassRecord.builder()
                .tenantId(tenantId)
                .incidentNo(incidentNo.trim())
                .instanceId(instance.getId())
                .instanceName(instance.getName())
                .dbName(safeDbName)
                .reason(reason.trim())
                .applicantUsername(applicantUser)
                .applicantName(resolveDisplayName(applicant))
                .coApproverUsername(coApprover.getUsername().trim())
                .coApproverName(resolveDisplayName(coApprover))
                .status("PENDING_CONFIRM")
                .confirmCodeHash(codeHash)
                .grantedAt(null)
                .expiresAt(requestedExpiry)
                .postReviewDueAt(postReviewDue)
                .postReviewStatus("PENDING_REVIEW")
                .createdAt(now)
                .updatedAt(now)
                .build();
        breakGlassRecordMapper.insert(record);

        // 尝试通过带外直发渠道向第二复核人发送一次性确认码
        String deliveryChannel = "NONE";
        if (imInteractiveCardService != null) {
            String notice = String.format(
                    "申请人【%s (%s)】针对实例【%s】发起封网应急破窗申请（故障单：%s，时长：%d 分钟）。\n"
                            + "抢修原因：%s\n"
                            + "一次性联合确认码：%s（30 分钟内有效，请核实故障单后再登录控制台确认放行）。",
                    record.getApplicantName(), applicantUser, instance.getName(),
                    record.getIncidentNo(), safeDuration, record.getReason(), confirmCode);
            deliveryChannel = imInteractiveCardService.sendDirectSecretToUser(
                    coApprover, "【双人应急破窗确认请求】故障单 " + record.getIncidentNo(), notice);
        }

        appendAuditSafe(applicantUser,
                "[BREAK_GLASS_REQUEST] recordId=" + record.getId()
                        + " incident=" + record.getIncidentNo()
                        + " instance=" + instance.getName()
                        + " coApprover=" + record.getCoApproverUsername()
                        + " durationMin=" + safeDuration,
                "BG_REQUEST");

        if (realtimeEventBus != null) {
            realtimeEventBus.publishSecurityAlert(
                    "收到双人应急破窗申请",
                    "申请人 " + record.getApplicantName() + " 对实例【" + instance.getName()
                            + "】发起破窗申请（故障单：" + record.getIncidentNo() + "），等待 " + record.getCoApproverName() + " 联合确认");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("record", record);
        result.put("confirmCode", confirmCode);
        result.put("durationMinutes", safeDuration);
        result.put("deliveryChannel", deliveryChannel);
        result.put("message", "应急破窗申请已创建，请将 6 位一次性确认码交由第二复核人【" + record.getCoApproverName() + "】核验并确认激活");
        return result;
    }

    /**
     * 2. 第二复核人联合确认并激活破窗豁免窗口
     */
    @Transactional(rollbackFor = Exception.class)
    public BreakGlassRecord confirmBreakGlass(Long recordId, SysUser coApprover,
                                              String confirmCode, String coApproverTotpCode) {
        if (coApprover == null || !StringUtils.hasText(coApprover.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (recordId == null) {
            throw new BusinessException("A0400", "破窗申请记录 ID 不能为空");
        }
        if (!StringUtils.hasText(confirmCode)) {
            throw new BusinessException("A0400", "请输入 6 位一次性确认码");
        }

        BreakGlassRecord record = breakGlassRecordMapper.selectById(recordId);
        if (record == null) {
            throw new BusinessException("A0404", "应急破窗申请记录不存在: #" + recordId);
        }
        if (!"PENDING_CONFIRM".equalsIgnoreCase(record.getStatus())) {
            throw new BusinessException("A0400", "当前破窗记录状态为【" + record.getStatus() + "】，仅待确认申请允许执行联合确认");
        }

        String actorUsername = coApprover.getUsername().trim();
        if (actorUsername.equalsIgnoreCase(record.getApplicantUsername())) {
            throw new BusinessException("A0403", "双人破窗合规校验失败：申请人本人严禁自行确认破窗");
        }
        if (!actorUsername.equalsIgnoreCase(record.getCoApproverUsername())) {
            throw new BusinessException("A0403", "权限不足：仅指定的第二复核人【" + record.getCoApproverUsername() + "】可确认本次破窗申请");
        }

        Date now = new Date();
        if (record.getCreatedAt() != null && (now.getTime() - record.getCreatedAt().getTime()) > CONFIRM_WINDOW_MILLIS) {
            record.setStatus("EXPIRED");
            record.setConfirmCodeHash(null);
            record.setUpdatedAt(now);
            breakGlassRecordMapper.updateById(record);
            throw new BusinessException("A0400", "该破窗确认请求已超过 30 分钟有效确认窗，请重新发起申请");
        }

        String expectedHash = hashConfirmCode(
                record.getTenantId() != null ? record.getTenantId() : currentTenant(),
                record.getApplicantUsername(),
                record.getCoApproverUsername(),
                confirmCode.trim());
        if (!constantTimeEqualsHex(expectedHash, record.getConfirmCodeHash())) {
            throw new BusinessException("A0403", "一次性确认码校验失败，请核对后重试");
        }

        if (totpService != null && totpService.isTotpEnabled(coApprover)) {
            if (!totpService.verifyUserCode(coApprover, coApproverTotpCode)) {
                throw new BusinessException("A0403", "第二复核人双因素动态口令 (2FA) 校验失败");
            }
        }

        long requestedDurationMs = DEFAULT_DURATION_MINUTES * 60_000L;
        if (record.getCreatedAt() != null && record.getExpiresAt() != null) {
            long delta = record.getExpiresAt().getTime() - record.getCreatedAt().getTime();
            long minMs = MIN_DURATION_MINUTES * 60_000L;
            long maxMs = MAX_DURATION_MINUTES * 60_000L;
            if (delta >= minMs && delta <= maxMs) {
                requestedDurationMs = delta;
            }
        }

        Date expiresAt = new Date(now.getTime() + requestedDurationMs);
        Date postReviewDueAt = new Date(now.getTime() + POST_REVIEW_DEADLINE_MILLIS);

        record.setStatus("ACTIVE");
        record.setGrantedAt(now);
        record.setExpiresAt(expiresAt);
        record.setPostReviewDueAt(postReviewDueAt);
        record.setPostReviewStatus("PENDING_REVIEW");
        record.setConfirmCodeHash(null); // 一次性消费即刻销毁摘要
        record.setUpdatedAt(now);
        breakGlassRecordMapper.updateById(record);

        String expireStr = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(expiresAt);
        String alertTitle = "【高危安全告警】双人应急破窗通道已激活";
        String alertDetail = String.format(
                "故障单号：%s\n目标实例：%s（库：%s）\n申请人：%s (%s)\n第二复核人：%s (%s)\n抢修原因：%s\n豁免到期时间：%s\n强制合规要求：须于 24 小时内由非申请人完成事后复盘补审。",
                record.getIncidentNo(),
                record.getInstanceName() != null ? record.getInstanceName() : ("#" + record.getInstanceId()),
                StringUtils.hasText(record.getDbName()) ? record.getDbName() : "实例级",
                record.getApplicantName(), record.getApplicantUsername(),
                record.getCoApproverName(), record.getCoApproverUsername(),
                record.getReason(), expireStr);

        broadcastHighPriorityAlert(alertTitle, alertDetail);
        appendAuditSafe(record.getApplicantUsername() + "+" + actorUsername,
                "[BREAK_GLASS_ACTIVATED] recordId=" + record.getId()
                        + " incident=" + record.getIncidentNo()
                        + " instanceId=" + record.getInstanceId()
                        + " expiresAt=" + expireStr,
                "BG_ACTIVE");
        return record;
    }

    /**
     * 3. 校验指定用户在指定实例上是否持有有效应急破窗豁免窗口（供时间窗口与执行门禁联动调用）
     */
    public boolean hasActiveBreakGlass(String username, Long instanceId) {
        if (!StringUtils.hasText(username) || instanceId == null || breakGlassRecordMapper == null) {
            return false;
        }
        try {
            Date now = new Date();
            BreakGlassRecord active = breakGlassRecordMapper.selectOne(
                    new QueryWrapper<BreakGlassRecord>()
                            .eq("applicant_username", username.trim())
                            .eq("instance_id", instanceId)
                            .eq("status", "ACTIVE")
                            .gt("expires_at", now)
                            .orderByDesc("expires_at")
                            .last("LIMIT 1"));
            return active != null;
        } catch (Exception e) {
            log.debug("查询应急破窗状态跳过: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 4. 24 小时事后强制复盘补审（严格执行复核人与申请人职责分离）
     */
    @Transactional(rollbackFor = Exception.class)
    public BreakGlassRecord completePostReview(Long recordId, SysUser reviewer,
                                               String reviewNotes, String rootCause, boolean verifiedOk) {
        if (reviewer == null || !StringUtils.hasText(reviewer.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (recordId == null) {
            throw new BusinessException("A0400", "破窗记录 ID 不能为空");
        }
        if (!StringUtils.hasText(reviewNotes)) {
            throw new BusinessException("A0400", "请填写事后审计复核结论说明");
        }
        if (!StringUtils.hasText(rootCause)) {
            throw new BusinessException("A0400", "请填写本次应急故障根因及后续改进措施");
        }

        BreakGlassRecord record = breakGlassRecordMapper.selectById(recordId);
        if (record == null) {
            throw new BusinessException("A0404", "应急破窗记录不存在: #" + recordId);
        }
        if ("PENDING_CONFIRM".equalsIgnoreCase(record.getStatus())) {
            throw new BusinessException("A0400", "该破窗申请尚未激活，无需事后补审");
        }
        if ("COMPLETED".equalsIgnoreCase(record.getPostReviewStatus())) {
            throw new BusinessException("A0400", "该破窗记录已完成事后复盘补审，请勿重复提交");
        }

        String reviewerUsername = reviewer.getUsername().trim();
        if (reviewerUsername.equalsIgnoreCase(record.getApplicantUsername())) {
            throw new BusinessException("A0403", "职责分离合规拦截：事后复盘补审人不能是破窗申请人本人，请由其他授权人员复核");
        }
        boolean isCoApprover = reviewerUsername.equalsIgnoreCase(record.getCoApproverUsername());
        if (!isCoApprover && !hasAnyRole(reviewer, CO_APPROVER_ROLES)) {
            throw new BusinessException("A0403", "权限不足：仅管理员、DBA、审计员或联合复核人可执行事后复盘补审");
        }

        Date now = new Date();
        String tag = verifiedOk ? "[核验合规] " : "[存在风险待整改] ";
        record.setPostReviewStatus("COMPLETED");
        record.setPostReviewBy(reviewerUsername);
        record.setPostReviewNotes(tag + reviewNotes.trim());
        record.setRootCause(rootCause.trim());
        record.setPostReviewedAt(now);
        record.setUpdatedAt(now);
        breakGlassRecordMapper.updateById(record);

        appendAuditSafe(reviewerUsername,
                "[BREAK_GLASS_POST_REVIEW] recordId=" + record.getId()
                        + " incident=" + record.getIncidentNo()
                        + " verifiedOk=" + verifiedOk
                        + " rootCause=" + rootCause.trim(),
                verifiedOk ? "BG_REVIEWED" : "BG_FLAGGED");
        return record;
    }

    /**
     * 5. 主动吊销正在生效或待确认的破窗通道
     */
    @Transactional(rollbackFor = Exception.class)
    public BreakGlassRecord revokeBreakGlass(Long recordId, SysUser operator, String reason) {
        if (operator == null || !StringUtils.hasText(operator.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        BreakGlassRecord record = breakGlassRecordMapper.selectById(recordId);
        if (record == null) {
            throw new BusinessException("A0404", "应急破窗记录不存在: #" + recordId);
        }
        String opUser = operator.getUsername().trim();
        boolean isParticipant = opUser.equalsIgnoreCase(record.getApplicantUsername())
                || opUser.equalsIgnoreCase(record.getCoApproverUsername());
        if (!isParticipant && !hasAnyRole(operator, FULL_VISIBILITY_ROLES)) {
            throw new BusinessException("A0403", "权限不足：无权吊销该应急破窗记录");
        }
        if ("EXPIRED".equalsIgnoreCase(record.getStatus()) || "REVOKED".equalsIgnoreCase(record.getStatus())) {
            return record;
        }

        Date now = new Date();
        record.setStatus("REVOKED");
        record.setConfirmCodeHash(null);
        record.setUpdatedAt(now);
        breakGlassRecordMapper.updateById(record);

        appendAuditSafe(opUser,
                "[BREAK_GLASS_REVOKED] recordId=" + record.getId()
                        + " incident=" + record.getIncidentNo()
                        + " reason=" + (StringUtils.hasText(reason) ? reason.trim() : "主动提前终止应急窗口"),
                "BG_REVOKED");
        return record;
    }

    /**
     * 6. 查询应急破窗台账列表
     */
    public List<BreakGlassRecord> listRecords(SysUser user, String status) {
        if (user == null || !StringUtils.hasText(user.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        QueryWrapper<BreakGlassRecord> qw = new QueryWrapper<BreakGlassRecord>()
                .orderByDesc("id")
                .last("LIMIT 100");
        if (StringUtils.hasText(status)) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        if (!hasAnyRole(user, FULL_VISIBILITY_ROLES)) {
            String uname = user.getUsername().trim();
            qw.and(w -> w.eq("applicant_username", uname).or().eq("co_approver_username", uname));
        }
        List<BreakGlassRecord> list = breakGlassRecordMapper.selectList(qw);
        if (list == null) {
            return Collections.emptyList();
        }
        Date now = new Date();
        for (BreakGlassRecord r : list) {
            if ("ACTIVE".equalsIgnoreCase(r.getStatus()) && r.getExpiresAt() != null && !r.getExpiresAt().after(now)) {
                r.setStatus("EXPIRED");
            }
            if (!"PENDING_CONFIRM".equalsIgnoreCase(r.getStatus())
                    && "PENDING_REVIEW".equalsIgnoreCase(r.getPostReviewStatus())
                    && r.getPostReviewDueAt() != null
                    && !r.getPostReviewDueAt().after(now)) {
                r.setPostReviewStatus("OVERDUE");
            }
        }
        return list;
    }

    /**
     * 7. 定时巡检：自动到期关闭失效破窗窗口，并将超过 24 小时未补审的记录翻转为 OVERDUE 并触发告警
     */
    @Scheduled(fixedDelay = 60_000L)
    public int detectExpiredAndOverdueReviews() {
        if (breakGlassRecordMapper == null) return 0;
        int overdueMarked = 0;
        final String previousTenant = TenantContextHolder.peekTenantId();
        try {
            if (previousTenant == null || previousTenant.isBlank()) {
                TenantContextHolder.setTenantId("1");
            }
            Date now = new Date();

            // 7.1 自动关闭已过期的 ACTIVE 破窗窗口
            List<BreakGlassRecord> expiredActives = breakGlassRecordMapper.selectList(
                    new QueryWrapper<BreakGlassRecord>()
                            .eq("status", "ACTIVE")
                            .le("expires_at", now)
                            .last("LIMIT 100"));
            if (expiredActives != null) {
                for (BreakGlassRecord rec : expiredActives) {
                    rec.setStatus("EXPIRED");
                    rec.setUpdatedAt(now);
                    breakGlassRecordMapper.updateById(rec);
                }
            }

            // 7.2 自动失效超 30 分钟未确认的 PENDING_CONFIRM 申请
            Date confirmCutoff = new Date(now.getTime() - CONFIRM_WINDOW_MILLIS);
            List<BreakGlassRecord> stalePending = breakGlassRecordMapper.selectList(
                    new QueryWrapper<BreakGlassRecord>()
                            .eq("status", "PENDING_CONFIRM")
                            .le("created_at", confirmCutoff)
                            .last("LIMIT 100"));
            if (stalePending != null) {
                for (BreakGlassRecord rec : stalePending) {
                    rec.setStatus("EXPIRED");
                    rec.setConfirmCodeHash(null);
                    rec.setUpdatedAt(now);
                    breakGlassRecordMapper.updateById(rec);
                }
            }

            // 7.3 巡检超过 24 小时仍未完成事后补审的记录，翻转 OVERDUE 并广播合规逾期告警
            List<BreakGlassRecord> overdueList = breakGlassRecordMapper.selectList(
                    new QueryWrapper<BreakGlassRecord>()
                            .in("status", List.of("ACTIVE", "EXPIRED", "REVOKED"))
                            .eq("post_review_status", "PENDING_REVIEW")
                            .le("post_review_due_at", now)
                            .last("LIMIT 100"));
            if (overdueList != null) {
                for (BreakGlassRecord rec : overdueList) {
                    rec.setPostReviewStatus("OVERDUE");
                    rec.setUpdatedAt(now);
                    breakGlassRecordMapper.updateById(rec);
                    overdueMarked++;

                    String title = "【合规逾期告警】应急破窗超过 24 小时未完成事后补审";
                    String detail = String.format(
                            "破窗记录 #%d（故障单：%s，实例：%s，申请人：%s，联合确认人：%s）已超出 24 小时事后复盘补审期限，请审计员或管理员立即跟进核查！",
                            rec.getId(), rec.getIncidentNo(),
                            rec.getInstanceName() != null ? rec.getInstanceName() : ("#" + rec.getInstanceId()),
                            rec.getApplicantUsername(), rec.getCoApproverUsername());
                    broadcastHighPriorityAlert(title, detail);
                    appendAuditSafe("system_compliance",
                            "[BREAK_GLASS_POST_REVIEW_OVERDUE] recordId=" + rec.getId() + " incident=" + rec.getIncidentNo(),
                            "BG_OVERDUE");
                }
            }
        } catch (Exception e) {
            log.debug("[BreakGlass] 定时巡检跳过: {}", e.getMessage());
        } finally {
            TenantContextHolder.setTenantId(previousTenant);
        }
        return overdueMarked;
    }

    // =========================================================================
    // 内部工具方法
    // =========================================================================

    private void broadcastHighPriorityAlert(String title, String detail) {
        if (imInteractiveCardService != null) {
            imInteractiveCardService.sendHighPriorityAlert(title, detail);
            return;
        }
        if (notificationConfigService != null) {
            try {
                NotificationConfigDTO cfg = notificationConfigService.getRawConfig();
                if (cfg != null) {
                    if (cfg.getDingtalk() != null && Boolean.TRUE.equals(cfg.getDingtalk().getEnabled())) {
                        notificationConfigService.sendDingtalkMessage(title, detail);
                    }
                    if (cfg.getFeishu() != null && Boolean.TRUE.equals(cfg.getFeishu().getEnabled())) {
                        notificationConfigService.sendFeishuMessage(title, detail, "FAILED", null);
                    }
                    if (cfg.getWechat() != null && Boolean.TRUE.equals(cfg.getWechat().getEnabled())
                            && StringUtils.hasText(cfg.getWechat().getWebhookUrl())) {
                        notificationConfigService.sendWecomWebhookMessage("### " + title + "\n" + detail);
                    }
                }
            } catch (Exception e) {
                log.warn("[BreakGlass] 广播安全告警失败: {}", e.getMessage());
            }
        }
        if (realtimeEventBus != null) {
            realtimeEventBus.publishSecurityAlert(title, detail);
        }
    }

    private void appendAuditSafe(String actor, String content, String status) {
        if (auditChainService == null) return;
        try {
            String safeActor = (actor != null && actor.length() > 100) ? actor.substring(0, 100) : actor;
            String safeStatus = (status != null && status.length() > 20) ? status.substring(0, 20) : status;
            auditChainService.appendAuditLog(0L, safeActor, content, 0L, safeStatus, null);
        } catch (Exception e) {
            log.warn("[BreakGlass] 写入防篡改审计链失败: {}", e.getMessage());
        }
    }

    private boolean hasAnyRole(SysUser user, Set<String> allowed) {
        if (user == null || allowed == null || allowed.isEmpty()) return false;
        List<String> roles = userDisplayNameService != null
                ? userDisplayNameService.parseRoles(user.getRole())
                : parseRolesFallback(user.getRole());
        for (String r : roles) {
            if (r != null && allowed.contains(r.trim().toUpperCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static List<String> parseRolesFallback(String raw) {
        if (raw == null || raw.isBlank()) return Collections.emptyList();
        List<String> list = new ArrayList<>();
        for (String tok : raw.split("[,\\[\\]\\s\"']+")) {
            if (!tok.isBlank()) list.add(tok.trim());
        }
        return list;
    }

    private String resolveDisplayName(SysUser user) {
        if (user == null) return "";
        if (StringUtils.hasText(user.getRealName())) return user.getRealName().trim();
        return user.getUsername() != null ? user.getUsername() : "";
    }

    private static int normalizeDuration(Integer durationMinutes) {
        if (durationMinutes == null || durationMinutes <= 0) {
            return DEFAULT_DURATION_MINUTES;
        }
        return Math.min(Math.max(durationMinutes, MIN_DURATION_MINUTES), MAX_DURATION_MINUTES);
    }

    public static String hashConfirmCode(String tenantId, String applicantUsername,
                                         String coApproverUsername, String confirmCode) {
        String material = "bg|"
                + (tenantId != null ? tenantId.trim() : "1") + "|"
                + (applicantUsername != null ? applicantUsername.trim().toLowerCase(Locale.ROOT) : "") + "|"
                + (coApproverUsername != null ? coApproverUsername.trim().toLowerCase(Locale.ROOT) : "") + "|"
                + (confirmCode != null ? confirmCode.trim() : "");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("确认码哈希计算失败", e);
        }
    }

    private static boolean constantTimeEqualsHex(String a, String b) {
        if (a == null || b == null || a.isBlank() || b.isBlank()) return false;
        return MessageDigest.isEqual(
                a.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                b.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    private static String currentTenant() {
        String tid = TenantContextHolder.getTenantId();
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }
}
