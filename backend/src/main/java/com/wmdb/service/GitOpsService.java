package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.GitOpsWebhookConfigMapper;
import com.wmdb.model.GitOpsWebhookConfig;
import com.wmdb.model.SqlTicket;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.OutboundUrlValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitOps 变更流水线集成服务（F15）
 * <p>
 * 支持 GitHub Pull Request / Push Webhook（HMAC-SHA256 签名验签）与 GitLab Merge Request / Push Webhook
 * （X-Gitlab-Token 常量时间校验），自动从 PR/MR 或 SQL 文件变更提取待执行 SQL，创建 Pacer 审核工单，
 * 并通过 GitHub / GitLab API 将审核结果与工单编号自动回写为 PR/MR 评论。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GitOpsService {

    private static final Pattern SQL_CODE_BLOCK = Pattern.compile("```sql\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);

    private final GitOpsWebhookConfigMapper configMapper;
    private final TicketService ticketService;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final ObjectMapper objectMapper;
    private final OutboundUrlValidator outboundUrlValidator;

    private final RestTemplate restTemplate = new RestTemplate(OutboundUrlValidator.createNoRedirectRequestFactory(5000, 10000));

    public List<Map<String, Object>> listConfigs() {
        List<GitOpsWebhookConfig> list = configMapper.selectList(new QueryWrapper<GitOpsWebhookConfig>()
                .eq("tenant_id", currentTenant())
                .orderByDesc("id"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (GitOpsWebhookConfig c : list) {
            out.add(toSafeView(c));
        }
        return out;
    }

    public Map<String, Object> saveConfig(Map<String, Object> req) {
        String name = str(req.get("name"));
        String provider = str(req.get("provider")).toUpperCase(Locale.ROOT);
        if (provider.isEmpty()) provider = "GITHUB";
        if (!"GITHUB".equals(provider) && !"GITLAB".equals(provider)) {
            throw new BusinessException("A0400", "GitOps 平台仅支持 GITHUB 或 GITLAB");
        }
        String repo = str(req.get("repoFullName"));
        if (name.isEmpty() || repo.isEmpty()) {
            throw new BusinessException("A0400", "配置名称与仓库标识（如 owner/repo）不能为空");
        }
        Long instanceId = req.get("instanceId") != null ? Long.parseLong(String.valueOf(req.get("instanceId"))) : null;
        String dbName = str(req.get("dbName"));
        if (instanceId == null || dbName.isEmpty()) {
            throw new BusinessException("A0400", "必须指定目标实例与数据库名称");
        }

        Long id = req.get("id") != null && !String.valueOf(req.get("id")).isBlank()
                ? Long.parseLong(String.valueOf(req.get("id"))) : null;
        GitOpsWebhookConfig entity = id != null ? configMapper.selectById(id) : null;
        boolean isNew = (entity == null);
        if (isNew) {
            entity = new GitOpsWebhookConfig();
            entity.setTenantId(currentTenant());
            entity.setCreatedAt(new Date());
        }

        entity.setName(name);
        entity.setProvider(provider);
        entity.setRepoFullName(repo);
        entity.setTargetBranch(str(req.get("targetBranch")).isEmpty() ? "main" : str(req.get("targetBranch")));
        entity.setApiBaseUrl(str(req.get("apiBaseUrl")).isEmpty()
                ? ("GITHUB".equals(provider) ? "https://api.github.com" : "https://gitlab.com/api/v4")
                : str(req.get("apiBaseUrl")));
        entity.setInstanceId(instanceId);
        entity.setDbName(dbName);
        entity.setSqlPathPattern(str(req.get("sqlPathPattern")).isEmpty() ? ".*\\.sql$" : str(req.get("sqlPathPattern")));
        entity.setSubmitterUsername(str(req.get("submitterUsername")).isEmpty() ? "admin" : str(req.get("submitterUsername")));
        entity.setEnabled(req.get("enabled") == null || Boolean.parseBoolean(String.valueOf(req.get("enabled"))));

        String rawSecret = str(req.get("secret"));
        if (!rawSecret.isEmpty() && !rawSecret.contains("****")) {
            entity.setSecretCipher(dbCredentialCrypto.encrypt(rawSecret));
        } else if (isNew && (entity.getSecretCipher() == null || entity.getSecretCipher().isEmpty())) {
            throw new BusinessException("A0400", "新建 GitOps Webhook 配置必须提供签名密钥 Secret");
        }

        String rawToken = str(req.get("apiToken"));
        if (!rawToken.isEmpty() && !rawToken.contains("****")) {
            entity.setApiTokenCipher(dbCredentialCrypto.encrypt(rawToken));
        }

        if (isNew) {
            configMapper.insert(entity);
        } else {
            configMapper.updateById(entity);
        }
        return toSafeView(entity);
    }

    public void deleteConfig(Long id) {
        if (id == null) return;
        configMapper.delete(new QueryWrapper<GitOpsWebhookConfig>()
                .eq("id", id)
                .eq("tenant_id", currentTenant()));
    }

    /**
     * 处理 GitHub Webhook（校验 X-Hub-Signature-256 HMAC-SHA256）
     */
    public Map<String, Object> handleGitHubWebhook(String signatureHeader, String eventType, String rawBody) {
        JsonNode payload = parseJson(rawBody);
        String repo = payload.path("repository").path("full_name").asText("");
        if (repo.isEmpty()) {
            throw new BusinessException("A0400", "GitHub Webhook 报文缺少 repository.full_name");
        }
        GitOpsWebhookConfig cfg = findMatchingConfig("GITHUB", repo);
        String secret = decryptSafe(cfg.getSecretCipher());
        if (!verifyGitHubSignature(secret, rawBody, signatureHeader)) {
            throw new BusinessException("A0301", "GitHub Webhook HMAC-SHA256 签名校验失败");
        }

        String prNumber = payload.path("pull_request").path("number").asText("");
        String title = payload.path("pull_request").path("title").asText(payload.path("head_commit").path("message").asText("GitHub SQL 变更"));
        String body = payload.path("pull_request").path("body").asText("");
        String sql = extractSqlFromPayload(payload, body);
        if (sql.isBlank()) {
            return Map.of("accepted", true, "skipped", true, "message", "未在 PR/Push 事件中检测到待审核的 SQL 内容");
        }

        return submitAndWriteBack(cfg, "GitHub", prNumber, title, sql);
    }

    /**
     * 处理 GitLab Webhook（常量时间校验 X-Gitlab-Token）
     */
    public Map<String, Object> handleGitLabWebhook(String tokenHeader, String eventType, String rawBody) {
        JsonNode payload = parseJson(rawBody);
        String repo = payload.path("project").path("path_with_namespace").asText("");
        if (repo.isEmpty()) {
            throw new BusinessException("A0400", "GitLab Webhook 报文缺少 project.path_with_namespace");
        }
        GitOpsWebhookConfig cfg = findMatchingConfig("GITLAB", repo);
        String secret = decryptSafe(cfg.getSecretCipher());
        if (!constantTimeEquals(secret, tokenHeader)) {
            throw new BusinessException("A0301", "GitLab Webhook Token 校验失败");
        }

        String mrIid = payload.path("object_attributes").path("iid").asText("");
        String title = payload.path("object_attributes").path("title").asText("GitLab MR SQL 变更");
        String desc = payload.path("object_attributes").path("description").asText("");
        String sql = extractSqlFromPayload(payload, desc);
        if (sql.isBlank()) {
            return Map.of("accepted", true, "skipped", true, "message", "未在 GitLab MR/Push 事件中检测到待审核的 SQL 内容");
        }

        return submitAndWriteBack(cfg, "GitLab", mrIid, title, sql);
    }

    public static boolean verifyGitHubSignature(String secret, String rawBody, String signatureHeader) {
        if (secret == null || secret.isEmpty() || signatureHeader == null || !signatureHeader.startsWith("sha256=")) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal((rawBody != null ? rawBody : "").getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder("sha256=");
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return constantTimeEquals(hex.toString(), signatureHeader.trim());
        } catch (Exception e) {
            return false;
        }
    }

    public static String extractSqlFromPayload(JsonNode payload, String markdownBody) {
        if (payload != null) {
            String direct = payload.path("sql_content").asText("").trim();
            if (!direct.isEmpty()) return direct;
            if (payload.has("sql_files") && payload.get("sql_files").isArray()) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode f : payload.get("sql_files")) {
                    String c = f.path("content").asText("").trim();
                    if (!c.isEmpty()) {
                        sb.append("-- File: ").append(f.path("path").asText("migration.sql")).append("\n").append(c).append("\n");
                    }
                }
                if (sb.length() > 0) return sb.toString().trim();
            }
        }
        if (markdownBody != null && !markdownBody.isBlank()) {
            Matcher m = SQL_CODE_BLOCK.matcher(markdownBody);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String block = m.group(1).trim();
                if (!block.isEmpty()) {
                    sb.append(block).append("\n");
                }
            }
            if (sb.length() > 0) return sb.toString().trim();
        }
        return "";
    }

    private Map<String, Object> submitAndWriteBack(GitOpsWebhookConfig cfg, String providerLabel, String prOrMrId, String title, String sql) {
        String prevTenant = TenantContextHolder.getTenantId();
        TenantContextHolder.setTenantId(cfg.getTenantId() != null ? cfg.getTenantId() : "1");
        try {
            String reason = "[GitOps/" + providerLabel + " " + cfg.getRepoFullName()
                    + (prOrMrId != null && !prOrMrId.isEmpty() ? " #" + prOrMrId : "") + "] " + title;
            String commentBody;
            Long ticketId = null;
            String status;
            try {
                SqlTicket ticket = ticketService.submitTicket(
                        cfg.getSubmitterUsername(),
                        cfg.getInstanceId(),
                        cfg.getDbName(),
                        "SQL_AUDIT",
                        reason,
                        sql,
                        null,
                        null,
                        null,
                        null
                );
                ticketId = ticket.getId();
                status = ticket.getStatus();
                cfg.setLastEventAt(new Date());
                cfg.setLastTicketId(ticketId);
                configMapper.updateById(cfg);
                commentBody = "✅ **稳骥 Pacer GitOps 自动审核已通过并创建变更工单**\n"
                        + "- 工单编号：`#" + ticketId + "`\n"
                        + "- 目标库：`" + cfg.getDbName() + "` (实例 #" + cfg.getInstanceId() + ")\n"
                        + "- 当前状态：`" + status + "`\n";
            } catch (Exception e) {
                status = "REJECTED_BY_AUDIT";
                commentBody = "❌ **稳骥 Pacer GitOps SQL 审核未通过**\n"
                        + "- 目标库：`" + cfg.getDbName() + "`\n"
                        + "- 拦截原因：" + e.getMessage() + "\n";
                postCommentIfConfigured(cfg, prOrMrId, commentBody);
                return Map.of("accepted", true, "auditPassed", false, "status", status, "message", e.getMessage());
            }

            boolean wroteBack = postCommentIfConfigured(cfg, prOrMrId, commentBody);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("accepted", true);
            res.put("auditPassed", true);
            res.put("ticketId", ticketId);
            res.put("status", status);
            res.put("commentWrittenBack", wroteBack);
            return res;
        } finally {
            if (prevTenant != null) TenantContextHolder.setTenantId(prevTenant);
            else TenantContextHolder.clear();
        }
    }

    private boolean postCommentIfConfigured(GitOpsWebhookConfig cfg, String prOrMrId, String commentMarkdown) {
        if (prOrMrId == null || prOrMrId.isBlank()) return false;
        String token = decryptSafe(cfg.getApiTokenCipher());
        if (token.isEmpty()) return false;
        String baseUrl = cfg.getApiBaseUrl() != null ? cfg.getApiBaseUrl().replaceAll("/+$", "") : "";
        if (baseUrl.isEmpty()) return false;
        String ssrfErr = outboundUrlValidator.validate(baseUrl, false);
        if (ssrfErr != null) {
            log.warn("GitOps 回写评论地址被 SSRF 拦截: {}", ssrfErr);
            return false;
        }
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            String url;
            Map<String, Object> body = new HashMap<>();
            if ("GITHUB".equalsIgnoreCase(cfg.getProvider())) {
                headers.setBearerAuth(token);
                headers.set("Accept", "application/vnd.github+json");
                url = baseUrl + "/repos/" + cfg.getRepoFullName() + "/issues/" + prOrMrId + "/comments";
                body.put("body", commentMarkdown);
            } else {
                headers.set("PRIVATE-TOKEN", token);
                String encodedProject = URLEncoder.encode(cfg.getRepoFullName(), StandardCharsets.UTF_8);
                url = baseUrl + "/projects/" + encodedProject + "/merge_requests/" + prOrMrId + "/notes";
                body.put("body", commentMarkdown);
            }
            restTemplate.postForEntity(url, new HttpEntity<>(body, headers), String.class);
            return true;
        } catch (Exception e) {
            log.warn("GitOps 回写 PR/MR 评论失败 ({} #{}): {}", cfg.getRepoFullName(), prOrMrId, e.getMessage());
            return false;
        }
    }

    private GitOpsWebhookConfig findMatchingConfig(String provider, String repoFullName) {
        GitOpsWebhookConfig cfg = configMapper.selectOne(new QueryWrapper<GitOpsWebhookConfig>()
                .eq("provider", provider)
                .eq("repo_full_name", repoFullName)
                .eq("enabled", true)
                .last("LIMIT 1"));
        if (cfg == null) {
            throw new BusinessException("A0404", "未找到已启用的 " + provider + " GitOps 仓库配置：" + repoFullName);
        }
        return cfg;
    }

    private JsonNode parseJson(String rawBody) {
        try {
            return objectMapper.readTree(rawBody != null ? rawBody : "{}");
        } catch (Exception e) {
            throw new BusinessException("A0400", "Webhook 请求体 JSON 格式无效");
        }
    }

    private String decryptSafe(String cipher) {
        if (cipher == null || cipher.isBlank()) return "";
        return dbCredentialCrypto.isEncryptedFormat(cipher) ? dbCredentialCrypto.decrypt(cipher) : cipher;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private Map<String, Object> toSafeView(GitOpsWebhookConfig c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        m.put("name", c.getName());
        m.put("provider", c.getProvider());
        m.put("repoFullName", c.getRepoFullName());
        m.put("targetBranch", c.getTargetBranch());
        m.put("apiBaseUrl", c.getApiBaseUrl());
        m.put("instanceId", c.getInstanceId());
        m.put("dbName", c.getDbName());
        m.put("sqlPathPattern", c.getSqlPathPattern());
        m.put("submitterUsername", c.getSubmitterUsername());
        m.put("enabled", c.getEnabled());
        m.put("hasSecret", c.getSecretCipher() != null && !c.getSecretCipher().isBlank());
        m.put("hasApiToken", c.getApiTokenCipher() != null && !c.getApiTokenCipher().isBlank());
        m.put("lastEventAt", c.getLastEventAt());
        m.put("lastTicketId", c.getLastTicketId());
        m.put("createdAt", c.getCreatedAt());
        return m;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String currentTenant() {
        String tid = TenantContextHolder.getTenantId();
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }
}
