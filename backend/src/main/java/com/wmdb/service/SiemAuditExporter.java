package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.SiemDeliveryLogMapper;
import com.wmdb.mapper.SiemExportConfigMapper;
import com.wmdb.model.SiemDeliveryLog;
import com.wmdb.model.SiemExportConfig;
import com.wmdb.model.SqlAuditLog;
import com.wmdb.model.SysUser;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.OutboundUrlValidator;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SIEM 实时审计外发与 WORM 不可变归档引擎（P3）
 * <p>
 * 1. 采用有界无阻塞队列 ({@code ArrayBlockingQueue(4096)}) + 单后台守护线程异步消费，绝不拖慢或阻塞 SQL 执行主链路；
 * 2. 支持 RFC 5424 Syslog (CEF 0 格式，UDP/TCP)、SSRF 安全校验的 HTTP JSON Webhook (可选 HMAC-SHA256 签名)
 *    以及本地每日追加 WORM JSONL 不可变归档（含逐行 SHA-256 及可选对象存储锁同步）；
 * 3. 提供连通性自测、实时投递吞吐指标与失败明细日志追踪。
 * </p>
 */
@Slf4j
@Service
public class SiemAuditExporter {

    public static final int QUEUE_CAPACITY = 4096;
    public static final int MAX_JSON_SQL_CHARS = 2048;
    public static final int MAX_CEF_SQL_CHARS = 512;

    private static final DateTimeFormatter UTC_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter UTC_DAY =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    private static final ObjectMapper SHARED_MAPPER = new ObjectMapper();

    private final SiemExportConfigMapper configMapper;
    private final SiemDeliveryLogMapper deliveryLogMapper;
    private final OutboundUrlValidator outboundUrlValidator;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final ObjectMapper objectMapper;
    private final StorageService storageService;
    private final AuditChainService auditChainService;

    private final ArrayBlockingQueue<SqlAuditLog> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicLong sentCount = new AtomicLong(0L);
    private final AtomicLong failedCount = new AtomicLong(0L);
    private final AtomicLong droppedCount = new AtomicLong(0L);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object wormFileLock = new Object();

    private volatile Thread workerThread;

    @Value("${wmdb.data-dir:./data}")
    private String dataDir = "./data";

    @org.springframework.context.annotation.Lazy
    @Autowired(required = false)
    private SiemKafkaPublisher siemKafkaPublisher;

    @Autowired
    public SiemAuditExporter(SiemExportConfigMapper configMapper,
                             SiemDeliveryLogMapper deliveryLogMapper,
                             OutboundUrlValidator outboundUrlValidator,
                             DbCredentialCrypto dbCredentialCrypto,
                             ObjectMapper objectMapper,
                             @Autowired(required = false) StorageService storageService,
                             @org.springframework.context.annotation.Lazy @Autowired(required = false) AuditChainService auditChainService) {
        this.configMapper = configMapper;
        this.deliveryLogMapper = deliveryLogMapper;
        this.outboundUrlValidator = outboundUrlValidator;
        this.dbCredentialCrypto = dbCredentialCrypto;
        this.objectMapper = objectMapper != null ? objectMapper : SHARED_MAPPER;
        this.storageService = storageService;
        this.auditChainService = auditChainService;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = (dataDir != null && !dataDir.isBlank()) ? dataDir.trim() : "./data";
    }

    @PostConstruct
    public void startWorker() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(this::drainLoop, "pacer-siem-exporter");
        t.setDaemon(true);
        this.workerThread = t;
        t.start();
    }

    @PreDestroy
    public void stopWorker() {
        running.set(false);
        Thread t = this.workerThread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(2000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 非阻塞投递审计事件至 SIEM 异步外发队列：队列满时仅递增丢弃计数，严禁阻塞或抛错影响主业务。
     */
    public boolean publishAsync(SqlAuditLog record) {
        if (record == null) {
            return false;
        }
        if (record.getTenantId() == null || record.getTenantId().isBlank()) {
            record.setTenantId(resolveTenantId());
        }
        boolean offered = queue.offer(record);
        if (!offered) {
            droppedCount.incrementAndGet();
            log.warn("[SIEM] Export queue full (capacity={}), dropped audit event id={}", QUEUE_CAPACITY, record.getId());
        }
        return offered;
    }

    public int getQueueDepth() {
        return queue.size();
    }

    public long getSentCount() {
        return sentCount.get();
    }

    public long getFailedCount() {
        return failedCount.get();
    }

    public long getDroppedCount() {
        return droppedCount.get();
    }

    // =========================================================================
    // 1. 纯静态格式化器（RFC 5424 CEF & SOC JSON Envelope）
    // =========================================================================

    /**
     * 构造标准 RFC 5424 + CEF:0 审计日志报文，严格转义管道符、反斜杠、等号与换行符，防止日志注入。
     */
    public static String formatRfc5424Cef(SqlAuditLog record, int facility) {
        int safeFacility = (facility >= 0 && facility <= 23) ? facility : 16;
        String status = (record != null && record.getStatus() != null && !record.getStatus().isBlank())
                ? record.getStatus().trim().toUpperCase(Locale.ROOT)
                : "UNKNOWN";
        int syslogSeverity = resolveSyslogSeverity(status);
        int cefSeverity = resolveCefSeverity(status);
        int pri = safeFacility * 8 + syslogSeverity;

        String timestamp = resolveTimestampUtc(record);
        String executor = (record != null && record.getExecutor() != null && !record.getExecutor().isBlank())
                ? record.getExecutor().trim() : "system_engine";
        String ticketId = (record != null && record.getTicketId() != null)
                ? String.valueOf(record.getTicketId()) : "0";
        long costMs = (record != null && record.getCostTimeMs() != null) ? record.getCostTimeMs() : 0L;
        int hashVersion = (record != null && record.getHashVersion() != null) ? record.getHashVersion() : 1;
        String currentHash = (record != null && record.getCurrentHash() != null) ? record.getCurrentHash() : "";
        String sql = truncate(record != null ? record.getExecuteSql() : "", MAX_CEF_SQL_CHARS);

        return "<" + pri + ">1 " + timestamp + " pacer-server pacer - SQL_AUDIT - "
                + "CEF:0|FWPT|Pacer|1.0|" + escapeCefHeader(status) + "|SQL Execution Audit|" + cefSeverity + "|"
                + "src=pacer "
                + "suser=" + escapeCefExtension(executor) + " "
                + "externalId=" + ticketId + " "
                + "outcome=" + escapeCefExtension(status) + " "
                + "rt=" + costMs + " "
                + "cs1Label=hashVersion cs1=" + hashVersion + " "
                + "cs2Label=currentHash cs2=" + escapeCefExtension(currentHash) + " "
                + "msg=" + escapeCefExtension(sql);
    }

    /**
     * 构造面向 SOC / SIEM 平台的结构化 JSON 事件映射（保留防篡改哈希链字段并截断超长 SQL）。
     */
    public static Map<String, Object> buildJsonEventMap(SqlAuditLog record) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("schemaVersion", "1.0");
        event.put("eventSource", "pacer");
        event.put("eventType", "SQL_AUDIT");
        event.put("auditLogId", record != null ? record.getId() : null);
        event.put("tenantId", (record != null && record.getTenantId() != null) ? record.getTenantId() : "1");
        event.put("ticketId", record != null ? record.getTicketId() : null);
        event.put("executor", (record != null && record.getExecutor() != null) ? record.getExecutor() : "system_engine");
        event.put("executeTime", resolveTimestampUtc(record));
        event.put("status", (record != null && record.getStatus() != null) ? record.getStatus() : "UNKNOWN");
        event.put("costTimeMs", (record != null && record.getCostTimeMs() != null) ? record.getCostTimeMs() : 0L);
        event.put("executeSql", truncate(record != null ? record.getExecuteSql() : "", MAX_JSON_SQL_CHARS));
        if (record != null && record.getErrorTrace() != null && !record.getErrorTrace().isBlank()) {
            event.put("errorTrace", truncate(record.getErrorTrace(), 512));
        }
        event.put("hashVersion", (record != null && record.getHashVersion() != null) ? record.getHashVersion() : 1);
        event.put("previousHash", record != null ? record.getPreviousHash() : null);
        event.put("currentHash", record != null ? record.getCurrentHash() : null);
        return event;
    }

    public static String formatJsonEvent(SqlAuditLog record) {
        return formatJsonEvent(record, SHARED_MAPPER);
    }

    public static String formatJsonEvent(SqlAuditLog record, ObjectMapper mapper) {
        try {
            ObjectMapper om = mapper != null ? mapper : SHARED_MAPPER;
            return om.writeValueAsString(buildJsonEventMap(record));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize SIEM audit event JSON", e);
        }
    }

    public static String signWebhookHmacSha256(String secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
            return "sha256=" + HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute SIEM webhook HMAC-SHA256 signature", e);
        }
    }

    // =========================================================================
    // 2. 配置管理、测试投递与状态查询
    // =========================================================================

    public SiemExportConfig getConfig() {
        String tenantId = resolveTenantId();
        SiemExportConfig existing = configMapper.selectOne(
                new QueryWrapper<SiemExportConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        if (existing != null) {
            return normalizeConfig(existing, tenantId);
        }
        return defaultConfig(tenantId);
    }

    public SiemExportConfig updateConfig(SysUser admin, SiemExportConfig req, String plainWebhookSecret) {
        if (req == null) {
            throw new BusinessException("A0400", "SIEM 审计外发配置不能为空");
        }
        String tenantId = resolveTenantId();
        String operator = (admin != null && admin.getUsername() != null && !admin.getUsername().isBlank())
                ? admin.getUsername().trim() : "admin";

        SiemExportConfig existing = configMapper.selectOne(
                new QueryWrapper<SiemExportConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        boolean isNew = (existing == null);
        SiemExportConfig target = isNew ? defaultConfig(tenantId) : normalizeConfig(existing, tenantId);

        if (req.getEnabled() != null) target.setEnabled(req.getEnabled());
        if (req.getSyslogEnabled() != null) target.setSyslogEnabled(req.getSyslogEnabled());
        if (req.getSyslogHost() != null) {
            String host = req.getSyslogHost().trim();
            if (host.indexOf('\r') >= 0 || host.indexOf('\n') >= 0) {
                throw new BusinessException("A0400", "Syslog 主机地址包含非法换行字符");
            }
            target.setSyslogHost(host);
        }
        if (req.getSyslogPort() != null) {
            if (req.getSyslogPort() < 1 || req.getSyslogPort() > 65535) {
                throw new BusinessException("A0400", "Syslog 端口必须在 1~65535 之间");
            }
            target.setSyslogPort(req.getSyslogPort());
        }
        if (req.getSyslogProtocol() != null && !req.getSyslogProtocol().isBlank()) {
            String proto = req.getSyslogProtocol().trim().toUpperCase(Locale.ROOT);
            if (!"UDP".equals(proto) && !"TCP".equals(proto)) {
                throw new BusinessException("A0400", "Syslog 传输协议仅支持 UDP 或 TCP");
            }
            target.setSyslogProtocol(proto);
        }
        if (req.getSyslogFacility() != null) {
            int fac = Math.max(0, Math.min(req.getSyslogFacility(), 23));
            target.setSyslogFacility(fac);
        }
        if (req.getWebhookEnabled() != null) target.setWebhookEnabled(req.getWebhookEnabled());
        if (req.getWebhookUrl() != null) {
            String url = req.getWebhookUrl().trim();
            if (!url.isEmpty() && Boolean.TRUE.equals(target.getWebhookEnabled()) && outboundUrlValidator != null) {
                outboundUrlValidator.validateOrThrow(url);
            }
            target.setWebhookUrl(url);
        }
        if (plainWebhookSecret != null && !plainWebhookSecret.isBlank()) {
            target.setWebhookSecretCipher(dbCredentialCrypto.encrypt(plainWebhookSecret.trim()));
        }
        if (req.getWormEnabled() != null) target.setWormEnabled(req.getWormEnabled());
        if (req.getWormBucket() != null) target.setWormBucket(trimNullable(req.getWormBucket(), 128));
        if (req.getWormPrefix() != null && !req.getWormPrefix().isBlank()) {
            String prefix = req.getWormPrefix().trim().replace("..", "");
            if (!prefix.endsWith("/")) prefix = prefix + "/";
            target.setWormPrefix(prefix);
        }
        if (req.getRetentionDays() != null) {
            target.setRetentionDays(Math.max(1, Math.min(req.getRetentionDays(), 3650)));
        }

        target.setTenantId(tenantId);
        target.setUpdatedBy(operator);
        target.setUpdatedAt(new Date());

        if (isNew) {
            configMapper.insert(target);
        } else {
            configMapper.updateById(target);
        }
        target.setHasWebhookSecret(target.getWebhookSecretCipher() != null && !target.getWebhookSecretCipher().isBlank());

        recordAuditSafe(operator, "SIEM_CONFIG_UPDATE",
                String.format("enabled=%s, syslog=%s, webhook=%s, worm=%s",
                        target.getEnabled(), target.getSyslogEnabled(),
                        target.getWebhookEnabled(), target.getWormEnabled()));
        return target;
    }

    /**
     * 发送一条合成测试审计事件至所有已启用的目标通道，同步返回逐通道连通性结果与耗时。
     */
    public Map<String, Object> testDelivery(SysUser admin) {
        String tenantId = resolveTenantId();
        String operator = (admin != null && admin.getUsername() != null && !admin.getUsername().isBlank())
                ? admin.getUsername().trim() : "admin";
        SiemExportConfig cfg = getConfig();

        Instant now = Instant.now();
        String utcNow = UTC_ISO.format(now);
        String testSql = "-- SIEM 审计通道连通性自测事件 (operator=" + operator + ")";
        SqlAuditLog synthetic = new SqlAuditLog();
        synthetic.setId(0L);
        synthetic.setTenantId(tenantId);
        synthetic.setTicketId(0L);
        synthetic.setExecutor(operator);
        synthetic.setExecuteTime(utcNow);
        synthetic.setExecuteSql(testSql);
        synthetic.setCostTimeMs(1L);
        synthetic.setStatus("TEST_PING");
        synthetic.setHashVersion(AuditChainService.HASH_VERSION_V2);
        synthetic.setPreviousHash(AuditChainService.GENESIS_HASH);
        synthetic.setCurrentHash(AuditChainService.computeHashV2(
                AuditChainService.GENESIS_HASH, 0L, operator, utcNow, "TEST_PING", 1L, testSql));
        synthetic.setCreatedAt(Date.from(now));

        List<Map<String, Object>> results = dispatchToEnabledTargets(cfg, synthetic, true);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("testedAt", utcNow);
        resp.put("enabled", Boolean.TRUE.equals(cfg.getEnabled()));
        resp.put("results", results);
        if (results.isEmpty()) {
            resp.put("message", "当前未启用任何外发通道（Syslog / Webhook / WORM），请至少开启一项后再测试");
        } else {
            long okCount = results.stream().filter(r -> Boolean.TRUE.equals(r.get("success"))).count();
            resp.put("message", String.format("连通性测试完成：%d / %d 个通道投递成功", okCount, results.size()));
        }
        return resp;
    }

    public Map<String, Object> getStatus(int logLimit) {
        int safeLimit = Math.max(1, Math.min(logLimit > 0 ? logLimit : 50, 200));
        SiemExportConfig cfg = getConfig();
        List<SiemDeliveryLog> logs = deliveryLogMapper.selectList(
                new QueryWrapper<SiemDeliveryLog>().orderByDesc("id").last("LIMIT " + safeLimit));
        if (logs == null) logs = Collections.emptyList();

        Thread t = this.workerThread;
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("enabled", Boolean.TRUE.equals(cfg.getEnabled()));
        status.put("queueDepth", queue.size());
        status.put("queueCapacity", QUEUE_CAPACITY);
        status.put("sentCount", sentCount.get());
        status.put("failedCount", failedCount.get());
        status.put("droppedCount", droppedCount.get());
        status.put("workerAlive", t != null && t.isAlive());
        status.put("deliveryLogs", logs);
        status.put("recentLogs", logs);
        return status;
    }

    // =========================================================================
    // 3. 后台守护消费与三通道实际投递实现
    // =========================================================================

    private void drainLoop() {
        while (running.get() || !queue.isEmpty()) {
            try {
                SqlAuditLog record = queue.poll(1, TimeUnit.SECONDS);
                if (record == null) {
                    continue;
                }
                String tenantId = (record.getTenantId() != null && !record.getTenantId().isBlank())
                        ? record.getTenantId().trim() : "1";
                TenantContextHolder.setTenantId(tenantId);
                try {
                    if (siemKafkaPublisher != null) {
                        siemKafkaPublisher.publishAsync(record, formatJsonEvent(record, objectMapper));
                    }
                    SiemExportConfig cfg = getConfig();
                    if (!Boolean.TRUE.equals(cfg.getEnabled())) {
                        continue;
                    }
                    dispatchToEnabledTargets(cfg, record, false);
                } catch (Exception ex) {
                    log.debug("[SIEM] Async dispatch error for audit id={}: {}", record.getId(), ex.getMessage());
                } finally {
                    TenantContextHolder.clear();
                }
            } catch (InterruptedException ie) {
                if (!running.get()) {
                    break;
                }
            }
        }
    }

    private List<Map<String, Object>> dispatchToEnabledTargets(SiemExportConfig cfg,
                                                               SqlAuditLog record,
                                                               boolean isTest) {
        List<Map<String, Object>> results = new ArrayList<>();
        if (cfg == null) return results;

        if (Boolean.TRUE.equals(cfg.getSyslogEnabled())) {
            results.add(executeTarget("SYSLOG", record, () -> deliverSyslog(cfg, record)));
        }
        if (Boolean.TRUE.equals(cfg.getWebhookEnabled())) {
            results.add(executeTarget("WEBHOOK", record, () -> deliverWebhook(cfg, record)));
        }
        if (Boolean.TRUE.equals(cfg.getWormEnabled())) {
            results.add(executeTarget("WORM", record, () -> deliverWormArchive(cfg, record)));
        }
        return results;
    }

    @FunctionalInterface
    private interface TargetSender {
        String send() throws Exception;
    }

    private Map<String, Object> executeTarget(String targetType, SqlAuditLog record, TargetSender sender) {
        long startNs = System.nanoTime();
        boolean ok = false;
        String errMsg = null;
        String preview = null;
        try {
            preview = sender.send();
            ok = true;
            sentCount.incrementAndGet();
        } catch (Exception ex) {
            errMsg = truncate(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName(), 500);
            failedCount.incrementAndGet();
            log.warn("[SIEM] Delivery to {} failed (auditId={}): {}", targetType, record.getId(), errMsg);
        }
        long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));

        try {
            SiemDeliveryLog logRow = SiemDeliveryLog.builder()
                    .tenantId(record.getTenantId() != null ? record.getTenantId() : resolveTenantId())
                    .auditLogId(record.getId())
                    .targetType(targetType)
                    .status(ok ? "SUCCESS" : "FAILED")
                    .latencyMs(latencyMs)
                    .errorMessage(errMsg)
                    .payloadPreview(truncate(preview, 500))
                    .createdAt(new Date())
                    .build();
            deliveryLogMapper.insert(logRow);
        } catch (Exception e) {
            log.debug("[SIEM] Persist delivery log skipped: {}", e.getMessage());
        }

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("targetType", targetType);
        item.put("success", ok);
        item.put("latencyMs", latencyMs);
        item.put("message", ok ? "投递成功" : errMsg);
        return item;
    }

    private String deliverSyslog(SiemExportConfig cfg, SqlAuditLog record) throws Exception {
        String host = cfg.getSyslogHost() != null ? cfg.getSyslogHost().trim() : "";
        if (host.isEmpty()) {
            throw new IllegalArgumentException("Syslog 目标主机不能为空");
        }
        int port = (cfg.getSyslogPort() != null && cfg.getSyslogPort() >= 1 && cfg.getSyslogPort() <= 65535)
                ? cfg.getSyslogPort() : 514;
        int facility = cfg.getSyslogFacility() != null ? cfg.getSyslogFacility() : 16;
        String protocol = cfg.getSyslogProtocol() != null ? cfg.getSyslogProtocol().trim().toUpperCase(Locale.ROOT) : "UDP";

        String cef = formatRfc5424Cef(record, facility);
        byte[] payload = ("TCP".equals(protocol) ? (cef + "\n") : cef).getBytes(StandardCharsets.UTF_8);

        if ("TCP".equals(protocol)) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 2000);
                socket.setSoTimeout(2000);
                OutputStream os = socket.getOutputStream();
                os.write(payload);
                os.flush();
            }
        } else {
            InetAddress address = InetAddress.getByName(host);
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setSoTimeout(2000);
                DatagramPacket packet = new DatagramPacket(payload, payload.length, address, port);
                socket.send(packet);
            }
        }
        return cef;
    }

    private String deliverWebhook(SiemExportConfig cfg, SqlAuditLog record) throws Exception {
        String urlStr = cfg.getWebhookUrl() != null ? cfg.getWebhookUrl().trim() : "";
        if (urlStr.isEmpty()) {
            throw new IllegalArgumentException("SIEM Webhook 目标地址不能为空");
        }
        if (outboundUrlValidator != null) {
            outboundUrlValidator.validateOrThrow(urlStr);
        }

        String jsonBody = formatJsonEvent(record, objectMapper);
        byte[] bodyBytes = jsonBody.getBytes(StandardCharsets.UTF_8);

        HttpURLConnection conn = (HttpURLConnection) URI.create(urlStr).toURL().openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(5000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("User-Agent", "Pacer-SIEM-Exporter/1.0");

            if (cfg.getWebhookSecretCipher() != null && !cfg.getWebhookSecretCipher().isBlank() && dbCredentialCrypto != null) {
                String secret = dbCredentialCrypto.decrypt(cfg.getWebhookSecretCipher());
                if (secret != null && !secret.isBlank()) {
                    conn.setRequestProperty("X-Pacer-Siem-Signature", signWebhookHmacSha256(secret, jsonBody));
                }
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(bodyBytes);
                os.flush();
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("SIEM Webhook 响应非成功状态码: HTTP " + code);
            }
        } finally {
            conn.disconnect();
        }
        return jsonBody;
    }

    private String deliverWormArchive(SiemExportConfig cfg, SqlAuditLog record) throws Exception {
        String eventJson = formatJsonEvent(record, objectMapper);
        String lineSha256 = sha256Hex(eventJson);
        Instant now = Instant.now();
        String day = UTC_DAY.format(now);
        String archivedAt = UTC_ISO.format(now);

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("sha256", lineSha256);
        envelope.put("archivedAt", archivedAt);
        envelope.put("retentionDays", cfg.getRetentionDays() != null ? cfg.getRetentionDays() : 180);
        envelope.put("event", buildJsonEventMap(record));
        String line = objectMapper.writeValueAsString(envelope) + "\n";

        Path wormDir = Path.of(dataDir, "audit-worm").normalize();
        Files.createDirectories(wormDir);
        Path dailyFile = wormDir.resolve("pacer-audit-" + day + ".jsonl");

        synchronized (wormFileLock) {
            Files.writeString(
                    dailyFile,
                    line,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        }

        // 若配置了对象存储 WORM 桶且存储客户端可用，则同步推送不可变归档对象（附带保留期与校验摘要元数据）
        String bucket = cfg.getWormBucket() != null ? cfg.getWormBucket().trim() : "";
        if (!bucket.isEmpty() && storageService != null && storageService.getMinioClient() != null) {
            try {
                MinioClient client = storageService.getMinioClient();
                String prefix = (cfg.getWormPrefix() != null && !cfg.getWormPrefix().isBlank())
                        ? cfg.getWormPrefix().trim() : "audit-worm/";
                if (!prefix.endsWith("/")) prefix = prefix + "/";
                String objKey = prefix + day + "/audit-" + (record.getId() != null ? record.getId() : System.currentTimeMillis())
                        + "-" + lineSha256.substring(0, 12) + ".jsonl";
                byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
                Map<String, String> meta = new LinkedHashMap<>();
                meta.put("worm-sha256", lineSha256);
                meta.put("worm-retention-days", String.valueOf(cfg.getRetentionDays() != null ? cfg.getRetentionDays() : 180));
                meta.put("worm-mode", "COMPLIANCE");
                client.putObject(
                        PutObjectArgs.builder()
                                .bucket(bucket)
                                .object(objKey)
                                .stream(new ByteArrayInputStream(bytes), bytes.length, -1)
                                .contentType("application/x-ndjson")
                                .userMetadata(meta)
                                .build()
                );
            } catch (Exception ex) {
                log.warn("[SIEM] Object storage WORM mirror skipped (local WORM file already committed): {}", ex.getMessage());
            }
        }
        return line.trim();
    }

    // =========================================================================
    // 内部工具方法
    // =========================================================================

    private static int resolveSyslogSeverity(String status) {
        if (status.contains("FAIL") || status.contains("ERROR") || status.contains("BLOCK") || status.contains("BROKEN")) {
            return 3; // Error
        }
        if (status.contains("WARN") || status.contains("REVOK") || status.contains("TERMINAT")) {
            return 4; // Warning
        }
        return 6; // Informational
    }

    private static int resolveCefSeverity(String status) {
        if (status.contains("FAIL") || status.contains("ERROR") || status.contains("BLOCK") || status.contains("BROKEN")) {
            return 8;
        }
        if (status.contains("WARN") || status.contains("REVOK") || status.contains("TERMINAT")) {
            return 5;
        }
        return 3;
    }

    private static String resolveTimestampUtc(SqlAuditLog record) {
        if (record != null && record.getExecuteTime() != null && !record.getExecuteTime().isBlank()) {
            return record.getExecuteTime().trim();
        }
        if (record != null && record.getCreatedAt() != null) {
            return UTC_ISO.format(record.getCreatedAt().toInstant());
        }
        return UTC_ISO.format(Instant.now());
    }

    public static String escapeCefHeader(String value) {
        if (value == null) return "";
        return value
                .replace("\\", "\\\\")
                .replace("|", "\\|")
                .replace("\r", " ")
                .replace("\n", " ");
    }

    public static String escapeCefExtension(String value) {
        if (value == null) return "";
        return value
                .replace("\\", "\\\\")
                .replace("=", "\\=")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static String trimNullable(String s, int maxLen) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static SiemExportConfig defaultConfig(String tenantId) {
        return SiemExportConfig.builder()
                .tenantId(tenantId)
                .enabled(false)
                .syslogEnabled(false)
                .syslogPort(514)
                .syslogProtocol("UDP")
                .syslogFacility(16)
                .webhookEnabled(false)
                .wormEnabled(false)
                .wormPrefix("audit-worm/")
                .retentionDays(180)
                .hasWebhookSecret(false)
                .build();
    }

    private static SiemExportConfig normalizeConfig(SiemExportConfig cfg, String tenantId) {
        if (cfg.getTenantId() == null || cfg.getTenantId().isBlank()) cfg.setTenantId(tenantId);
        if (cfg.getEnabled() == null) cfg.setEnabled(false);
        if (cfg.getSyslogEnabled() == null) cfg.setSyslogEnabled(false);
        if (cfg.getSyslogPort() == null || cfg.getSyslogPort() <= 0) cfg.setSyslogPort(514);
        if (cfg.getSyslogProtocol() == null || cfg.getSyslogProtocol().isBlank()) cfg.setSyslogProtocol("UDP");
        if (cfg.getSyslogFacility() == null) cfg.setSyslogFacility(16);
        if (cfg.getWebhookEnabled() == null) cfg.setWebhookEnabled(false);
        if (cfg.getWormEnabled() == null) cfg.setWormEnabled(false);
        if (cfg.getWormPrefix() == null || cfg.getWormPrefix().isBlank()) cfg.setWormPrefix("audit-worm/");
        if (cfg.getRetentionDays() == null || cfg.getRetentionDays() <= 0) cfg.setRetentionDays(180);
        cfg.setHasWebhookSecret(cfg.getWebhookSecretCipher() != null && !cfg.getWebhookSecretCipher().isBlank());
        return cfg;
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [SIEM] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append SIEM audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }
}
