package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.SiemKafkaConfigMapper;
import com.wmdb.model.SiemKafkaConfig;
import com.wmdb.model.SqlAuditLog;
import com.wmdb.model.SysUser;
import com.wmdb.security.DbCredentialCrypto;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.config.SaslConfigs;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * SIEM 实时审计事件 Kafka 流发布器（P4）
 * <p>
 * 1. 严格惰性初始化：未启用或未配置集群地址时绝不创建 Kafka 连接或后台线程，零额外开销；
 * 2. 支持 {@code PLAINTEXT} / {@code SSL} / {@code SASL_PLAINTEXT} / {@code SASL_SSL}
 *    与 {@code PLAIN} / {@code SCRAM-SHA-256} / {@code SCRAM-SHA-512} 认证（密码静态加密存储）；
 * 3. 非阻塞异步发送，自动统计成功/失败计数并在配置变更及应用关闭时优雅释放连接资源。
 * </p>
 */
@Slf4j
@Service
public class SiemKafkaPublisher {

    public static final String DEFAULT_TOPIC = "pacer-audit-events";
    public static final Set<String> VALID_PROTOCOLS = Set.of("PLAINTEXT", "SSL", "SASL_PLAINTEXT", "SASL_SSL");
    public static final Set<String> VALID_SASL_MECHANISMS = Set.of("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512");
    public static final Set<String> VALID_ACKS = Set.of("all", "1", "0");

    private static final Pattern SAFE_TOPIC_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,128}$");
    private static final String MASK_PLACEHOLDER = "********";
    private static final ObjectMapper SHARED_MAPPER = new ObjectMapper();
    private static final DateTimeFormatter UTC_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    @FunctionalInterface
    public interface ProducerFactory {
        Producer<String, String> create(Properties props);
    }

    private record ProducerHolder(String configFingerprint, Producer<String, String> producer) {}

    private final SiemKafkaConfigMapper configMapper;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final ObjectMapper objectMapper;
    private final AuditChainService auditChainService;

    private final ConcurrentHashMap<String, ProducerHolder> producersByTenant = new ConcurrentHashMap<>();
    private final Object producerLifecycleLock = new Object();
    private final AtomicLong sentCount = new AtomicLong(0L);
    private final AtomicLong failedCount = new AtomicLong(0L);

    private volatile ProducerFactory producerFactory = KafkaProducer::new;
    private volatile Date lastSuccessAt;
    private volatile String lastError;

    @Autowired
    public SiemKafkaPublisher(SiemKafkaConfigMapper configMapper,
                              DbCredentialCrypto dbCredentialCrypto,
                              @Autowired(required = false) ObjectMapper objectMapper,
                              @Lazy @Autowired(required = false) AuditChainService auditChainService) {
        this.configMapper = configMapper;
        this.dbCredentialCrypto = dbCredentialCrypto;
        this.objectMapper = objectMapper != null ? objectMapper : SHARED_MAPPER;
        this.auditChainService = auditChainService;
    }

    /**
     * 供单元测试注入可观测的模拟 ProducerFactory。
     */
    public void setProducerFactory(ProducerFactory producerFactory) {
        if (producerFactory != null) {
            this.producerFactory = producerFactory;
        }
    }

    public long getSentCount() {
        return sentCount.get();
    }

    public long getFailedCount() {
        return failedCount.get();
    }

    public int getActiveProducerCount() {
        return producersByTenant.size();
    }

    public Date getLastSuccessAt() {
        return lastSuccessAt;
    }

    public String getLastError() {
        return lastError;
    }

    // =========================================================================
    // 1. 纯静态 Kafka 客户端属性构建器（可离线单测）
    // =========================================================================

    /**
     * 根据持久化配置与解密后的 SASL 密码构造标准 Kafka Producer 属性表。
     */
    public static Properties buildKafkaProperties(SiemKafkaConfig cfg, String plainSaslPassword) {
        return buildKafkaProperties(cfg, plainSaslPassword, false);
    }

    public static Properties buildKafkaProperties(SiemKafkaConfig cfg, String plainSaslPassword, boolean shortTestTimeout) {
        if (cfg == null || cfg.getBootstrapServers() == null || cfg.getBootstrapServers().isBlank()) {
            throw new BusinessException("A0400", "Kafka 集群地址 (bootstrapServers) 不能为空");
        }
        String servers = cfg.getBootstrapServers().trim();
        if (servers.indexOf('\r') >= 0 || servers.indexOf('\n') >= 0 || servers.indexOf('\0') >= 0) {
            throw new BusinessException("A0400", "Kafka 集群地址包含非法控制字符");
        }
        String protocol = normalizeProtocol(cfg.getSecurityProtocol());
        String acks = normalizeAcks(cfg.getAcks());

        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, servers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, acks);
        props.put(ProducerConfig.RETRIES_CONFIG, shortTestTimeout ? "0" : "2");
        props.put(ProducerConfig.LINGER_MS_CONFIG, shortTestTimeout ? "0" : "10");
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "3000");
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, shortTestTimeout ? "3000" : "5000");
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, shortTestTimeout ? "5000" : "10000");
        props.put(ProducerConfig.CLIENT_ID_CONFIG, "pacer-siem-producer");
        props.put(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, protocol);

        if (protocol.startsWith("SASL_")) {
            String mechanism = normalizeSaslMechanism(cfg.getSaslMechanism());
            String username = cfg.getSaslUsername() != null ? cfg.getSaslUsername().trim() : "";
            String password = plainSaslPassword != null ? plainSaslPassword : "";
            if (username.isEmpty() || password.isEmpty()) {
                throw new BusinessException("A0400", "启用 SASL 认证协议时必须配置 SASL 用户名与密码");
            }
            props.put(SaslConfigs.SASL_MECHANISM, mechanism);
            String loginModule = "PLAIN".equals(mechanism)
                    ? "org.apache.kafka.common.security.plain.PlainLoginModule"
                    : "org.apache.kafka.common.security.scram.ScramLoginModule";
            String jaas = loginModule + " required username=\"" + escapeJaasValue(username)
                    + "\" password=\"" + escapeJaasValue(password) + "\";";
            props.put(SaslConfigs.SASL_JAAS_CONFIG, jaas);
        }
        return props;
    }

    // =========================================================================
    // 2. 非阻塞异步投递与生命周期清理
    // =========================================================================

    /**
     * 非阻塞异步投递单条审计 JSON 事件至 Kafka。
     * 若未启用或未配置 bootstrapServers，直接空操作返回 {@code false}，绝不创建任何连接。
     */
    public boolean publishAsync(SqlAuditLog record, String jsonPayload) {
        if (record == null || jsonPayload == null || jsonPayload.isBlank()) {
            return false;
        }
        String tenantId = (record.getTenantId() != null && !record.getTenantId().isBlank())
                ? record.getTenantId().trim() : resolveTenantId();
        try {
            SiemKafkaConfig cfg = loadConfigForTenant(tenantId);
            if (cfg == null
                    || !Boolean.TRUE.equals(cfg.getEnabled())
                    || cfg.getBootstrapServers() == null
                    || cfg.getBootstrapServers().isBlank()) {
                return false;
            }
            Producer<String, String> producer = getOrCreateProducer(tenantId, cfg);
            if (producer == null) {
                return false;
            }
            String topic = (cfg.getTopic() != null && !cfg.getTopic().isBlank())
                    ? cfg.getTopic().trim() : DEFAULT_TOPIC;
            String key = tenantId + ":" + (record.getTicketId() != null ? record.getTicketId() : 0L);

            producer.send(new ProducerRecord<>(topic, key, jsonPayload), (metadata, exception) -> {
                if (exception != null) {
                    failedCount.incrementAndGet();
                    lastError = truncate(exception.getMessage() != null
                            ? exception.getMessage() : exception.getClass().getSimpleName(), 300);
                    log.warn("[SIEM-Kafka] Async publish failed (topic={}, auditId={}): {}",
                            topic, record.getId(), lastError);
                } else {
                    sentCount.incrementAndGet();
                    lastSuccessAt = new Date();
                }
            });
            return true;
        } catch (Exception ex) {
            failedCount.incrementAndGet();
            lastError = truncate(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName(), 300);
            log.warn("[SIEM-Kafka] Enqueue audit event failed (auditId={}): {}", record.getId(), lastError);
            return false;
        }
    }

    @PreDestroy
    public void closeAllProducers() {
        List<Producer<String, String>> toClose = new ArrayList<>();
        synchronized (producerLifecycleLock) {
            for (ProducerHolder holder : producersByTenant.values()) {
                if (holder != null && holder.producer() != null) {
                    toClose.add(holder.producer());
                }
            }
            producersByTenant.clear();
        }
        for (Producer<String, String> p : toClose) {
            closeQuietly(p);
        }
    }

    // =========================================================================
    // 3. 配置管理与连通性测试
    // =========================================================================

    public SiemKafkaConfig getConfig() {
        String tenantId = resolveTenantId();
        SiemKafkaConfig cfg = loadConfigForTenant(tenantId);
        if (cfg == null) {
            cfg = defaultConfig(tenantId);
        }
        return hydrateMetrics(normalizeConfig(cfg, tenantId));
    }

    public SiemKafkaConfig updateConfig(SysUser admin, Map<String, Object> req) {
        if (req == null) {
            throw new BusinessException("A0400", "SIEM Kafka 通道配置不能为空");
        }
        String tenantId = resolveTenantId();
        String operator = operatorName(admin);

        SiemKafkaConfig existing = configMapper.selectOne(
                new QueryWrapper<SiemKafkaConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        boolean isNew = (existing == null);
        SiemKafkaConfig target = isNew ? defaultConfig(tenantId) : normalizeConfig(existing, tenantId);

        if (req.containsKey("enabled") && req.get("enabled") != null) {
            target.setEnabled(parseBoolean(req.get("enabled"), false));
        }
        if (req.containsKey("bootstrapServers")) {
            String bs = asTrimmedString(req.get("bootstrapServers"));
            if (bs != null && (bs.indexOf('\r') >= 0 || bs.indexOf('\n') >= 0 || bs.indexOf('\0') >= 0)) {
                throw new BusinessException("A0400", "Kafka 集群地址包含非法控制字符");
            }
            target.setBootstrapServers(bs != null && !bs.isEmpty() ? truncate(bs, 512) : null);
        }
        if (req.containsKey("topic")) {
            String topic = asTrimmedString(req.get("topic"));
            if (topic == null || topic.isEmpty()) {
                topic = DEFAULT_TOPIC;
            }
            if (!SAFE_TOPIC_PATTERN.matcher(topic).matches()) {
                throw new BusinessException("A0400", "Kafka Topic 名称仅支持字母、数字、点、下划线与连字符");
            }
            target.setTopic(topic);
        }
        if (req.containsKey("securityProtocol") && req.get("securityProtocol") != null) {
            target.setSecurityProtocol(normalizeProtocol(asTrimmedString(req.get("securityProtocol"))));
        }
        if (req.containsKey("saslMechanism")) {
            String mech = asTrimmedString(req.get("saslMechanism"));
            target.setSaslMechanism(mech != null && !mech.isEmpty() ? normalizeSaslMechanism(mech) : null);
        }
        if (req.containsKey("saslUsername")) {
            String user = asTrimmedString(req.get("saslUsername"));
            target.setSaslUsername(user != null && !user.isEmpty() ? truncate(user, 128) : null);
        }
        if (req.containsKey("acks") && req.get("acks") != null) {
            target.setAcks(normalizeAcks(asTrimmedString(req.get("acks"))));
        }

        String plainSaslPwd = asTrimmedString(req.get("saslPassword"));
        if (plainSaslPwd != null && !plainSaslPwd.isEmpty() && !MASK_PLACEHOLDER.equals(plainSaslPwd)) {
            target.setSaslPasswordCipher(dbCredentialCrypto.encrypt(plainSaslPwd));
        }

        if (Boolean.TRUE.equals(target.getEnabled())
                && (target.getBootstrapServers() == null || target.getBootstrapServers().isBlank())) {
            throw new BusinessException("A0400", "启用 SIEM Kafka 通道时必须填写集群地址 (bootstrapServers)");
        }

        target.setTenantId(tenantId);
        target.setUpdatedBy(operator);
        target.setUpdatedAt(new Date());

        if (isNew) {
            configMapper.insert(target);
        } else {
            configMapper.updateById(target);
        }

        // 配置变更后立即释放该租户旧 Producer，确保新配置即刻生效
        evictTenantProducer(tenantId);

        recordAuditSafe(operator, "SIEM_KAFKA_UPD",
                String.format("enabled=%s, topic=%s, protocol=%s, acks=%s",
                        target.getEnabled(), target.getTopic(), target.getSecurityProtocol(), target.getAcks()));
        return hydrateMetrics(normalizeConfig(target, tenantId));
    }

    /**
     * 发送一条合成测试审计消息至目标 Kafka Topic，校验集群连通性、SASL/TLS 握手与写入回执。
     */
    public Map<String, Object> testConnection(SysUser admin) {
        String tenantId = resolveTenantId();
        String operator = operatorName(admin);
        SiemKafkaConfig cfg = getConfig();
        if (cfg.getBootstrapServers() == null || cfg.getBootstrapServers().isBlank()) {
            throw new BusinessException("A0400", "请先填写 Kafka 集群地址 (bootstrapServers) 再执行连通性测试");
        }

        String plainPwd = decryptSaslPassword(cfg);
        Properties props = buildKafkaProperties(cfg, plainPwd, true);
        String topic = (cfg.getTopic() != null && !cfg.getTopic().isBlank()) ? cfg.getTopic().trim() : DEFAULT_TOPIC;

        long startNs = System.nanoTime();
        Producer<String, String> testProducer = null;
        try {
            Map<String, Object> pingPayload = new LinkedHashMap<>();
            pingPayload.put("schemaVersion", "1.0");
            pingPayload.put("eventSource", "pacer");
            pingPayload.put("eventType", "SIEM_KAFKA_TEST");
            pingPayload.put("tenantId", tenantId);
            pingPayload.put("operator", operator);
            pingPayload.put("timestamp", UTC_ISO.format(Instant.now()));
            String json = objectMapper.writeValueAsString(pingPayload);

            testProducer = producerFactory.create(props);
            Future<RecordMetadata> fut = testProducer.send(new ProducerRecord<>(topic, tenantId + ":test", json));
            RecordMetadata md = fut.get(5, TimeUnit.SECONDS);

            long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("topic", md != null ? md.topic() : topic);
            resp.put("partition", md != null ? md.partition() : 0);
            resp.put("offset", md != null ? md.offset() : 0L);
            resp.put("latencyMs", latencyMs);
            resp.put("testedAt", UTC_ISO.format(Instant.now()));
            resp.put("message", String.format("Kafka 实时审计通道连通性测试通过（Topic=%s，耗时 %d ms）", topic, latencyMs));
            return resp;
        } catch (Exception ex) {
            long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
            String errMsg = truncate(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName(), 300);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", false);
            resp.put("topic", topic);
            resp.put("latencyMs", latencyMs);
            resp.put("testedAt", UTC_ISO.format(Instant.now()));
            resp.put("error", errMsg);
            resp.put("message", "Kafka 通道连接或写入失败：" + errMsg);
            return resp;
        } finally {
            closeQuietly(testProducer);
        }
    }

    // =========================================================================
    // 内部辅助方法
    // =========================================================================

    private Producer<String, String> getOrCreateProducer(String tenantId, SiemKafkaConfig cfg) {
        String fp = fingerprintConfig(cfg);
        ProducerHolder existing = producersByTenant.get(tenantId);
        if (existing != null && fp.equals(existing.configFingerprint())) {
            return existing.producer();
        }
        Producer<String, String> oldProducer = null;
        Producer<String, String> activeProducer;
        synchronized (producerLifecycleLock) {
            existing = producersByTenant.get(tenantId);
            if (existing != null && fp.equals(existing.configFingerprint())) {
                return existing.producer();
            }
            if (existing != null) {
                oldProducer = existing.producer();
            }
            Properties props = buildKafkaProperties(cfg, decryptSaslPassword(cfg), false);
            activeProducer = producerFactory.create(props);
            producersByTenant.put(tenantId, new ProducerHolder(fp, activeProducer));
        }
        if (oldProducer != null) {
            closeQuietly(oldProducer);
        }
        return activeProducer;
    }

    private void evictTenantProducer(String tenantId) {
        ProducerHolder removed;
        synchronized (producerLifecycleLock) {
            removed = producersByTenant.remove(tenantId);
        }
        if (removed != null) {
            closeQuietly(removed.producer());
        }
    }

    private SiemKafkaConfig loadConfigForTenant(String tenantId) {
        if (configMapper == null) return null;
        SiemKafkaConfig cfg = configMapper.selectByTenantIgnoreInterceptor(tenantId);
        if (cfg == null) {
            cfg = configMapper.selectOne(new QueryWrapper<SiemKafkaConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        }
        return cfg;
    }

    private String decryptSaslPassword(SiemKafkaConfig cfg) {
        if (cfg == null || cfg.getSaslPasswordCipher() == null || cfg.getSaslPasswordCipher().isBlank()) {
            return null;
        }
        return dbCredentialCrypto != null ? dbCredentialCrypto.decrypt(cfg.getSaslPasswordCipher()) : null;
    }

    private static String fingerprintConfig(SiemKafkaConfig cfg) {
        String raw = String.join("|",
                nonNull(cfg.getBootstrapServers()),
                nonNull(cfg.getTopic()),
                nonNull(cfg.getSecurityProtocol()),
                nonNull(cfg.getSaslMechanism()),
                nonNull(cfg.getSaslUsername()),
                nonNull(cfg.getSaslPasswordCipher()),
                nonNull(cfg.getAcks()));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    private static String normalizeProtocol(String protocol) {
        String p = (protocol == null || protocol.isBlank()) ? "PLAINTEXT" : protocol.trim().toUpperCase(Locale.ROOT);
        if (!VALID_PROTOCOLS.contains(p)) {
            throw new BusinessException("A0400", "不支持的 Kafka 安全协议：" + protocol);
        }
        return p;
    }

    private static String normalizeSaslMechanism(String mechanism) {
        String m = (mechanism == null || mechanism.isBlank()) ? "PLAIN" : mechanism.trim().toUpperCase(Locale.ROOT);
        if (!VALID_SASL_MECHANISMS.contains(m)) {
            throw new BusinessException("A0400", "不支持的 SASL 认证机制：" + mechanism);
        }
        return m;
    }

    private static String normalizeAcks(String acks) {
        String a = (acks == null || acks.isBlank()) ? "all" : acks.trim().toLowerCase(Locale.ROOT);
        if ("-1".equals(a)) a = "all";
        if (!VALID_ACKS.contains(a)) {
            throw new BusinessException("A0400", "Kafka acks 仅支持 all / 1 / 0");
        }
        return a;
    }

    private static String escapeJaasValue(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void closeQuietly(Producer<String, String> producer) {
        if (producer != null) {
            try {
                producer.close(Duration.ofSeconds(3));
            } catch (Exception e) {
                log.debug("[SIEM-Kafka] Close producer note: {}", e.getMessage());
            }
        }
    }

    private SiemKafkaConfig hydrateMetrics(SiemKafkaConfig cfg) {
        cfg.setSentCount(sentCount.get());
        cfg.setFailedCount(failedCount.get());
        cfg.setLastSuccessAt(lastSuccessAt);
        cfg.setLastError(lastError);
        return cfg;
    }

    private static SiemKafkaConfig defaultConfig(String tenantId) {
        return SiemKafkaConfig.builder()
                .tenantId(tenantId)
                .enabled(false)
                .topic(DEFAULT_TOPIC)
                .securityProtocol("PLAINTEXT")
                .acks("all")
                .hasSaslPassword(false)
                .build();
    }

    private static SiemKafkaConfig normalizeConfig(SiemKafkaConfig cfg, String tenantId) {
        if (cfg.getTenantId() == null || cfg.getTenantId().isBlank()) cfg.setTenantId(tenantId);
        if (cfg.getEnabled() == null) cfg.setEnabled(false);
        if (cfg.getTopic() == null || cfg.getTopic().isBlank()) cfg.setTopic(DEFAULT_TOPIC);
        if (cfg.getSecurityProtocol() == null || cfg.getSecurityProtocol().isBlank()) cfg.setSecurityProtocol("PLAINTEXT");
        if (cfg.getAcks() == null || cfg.getAcks().isBlank()) cfg.setAcks("all");
        cfg.setHasSaslPassword(cfg.getSaslPasswordCipher() != null && !cfg.getSaslPasswordCipher().isBlank());
        return cfg;
    }

    private static String asTrimmedString(Object v) {
        return v == null ? null : String.valueOf(v).trim();
    }

    private static boolean parseBoolean(Object v, boolean fallback) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(v).trim();
        if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
        if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
        return fallback;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static String operatorName(SysUser user) {
        return (user != null && user.getUsername() != null && !user.getUsername().isBlank())
                ? user.getUsername().trim() : "admin";
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [SIEM-KAFKA] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append SIEM Kafka audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }
}
