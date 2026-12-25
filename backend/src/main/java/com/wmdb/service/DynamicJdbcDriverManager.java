package com.wmdb.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.*;
import com.wmdb.security.JdbcUrlSecurityValidator;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.CodeSigner;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.Certificate;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 零重启 JDBC 驱动热更新与隔离类加载管理器
 * <p>
 * 1. 基于 Child-First {@link HotDriverClassLoader} 隔离加载外置驱动 JAR，支持新版驱动无重启覆盖内置旧版驱动；
 * 2. 自动扫描 {@code META-INF/services/java.sql.Driver} 与常见驱动入口，识别版本号并推断目标引擎类型；
 * 3. 通过 {@code driver_manifest.json} 持久化驱动绑定关系，服务重启后自动恢复热加载状态；
 * 4. 严格校验文件后缀、单段安全文件名、ZIP 魔数、64MB 大小上限与合法驱动实现，采用临时文件原子落盘并安全释放类加载器句柄；
 * 5. 驱动上传/重载/切换/删除时通过回调立即驱逐 {@link TargetDataSourceManager} 对应连接池，使新连接即刻切换至新驱动。
 * </p>
 */
@Slf4j
@Component
public class DynamicJdbcDriverManager {

    public static final String SOURCE_EXTERNAL_HOT = "EXTERNAL_HOT";
    public static final String SOURCE_BUILTIN = "BUILTIN";
    public static final String SOURCE_NONE = "NONE";

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_MISSING = "MISSING";

    public static final long MAX_JAR_BYTES = 64L * 1024L * 1024L;
    private static final int MAX_ZIP_ENTRIES = 50_000;
    private static final String MANIFEST_FILE_NAME = "driver_manifest.json";
    private static final String STAGING_DIR_NAME = ".staging";
    private static final String DRIVER_SERVICE_ENTRY = "META-INF/services/java.sql.Driver";

    private static final Pattern SAFE_JAR_FILENAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.jar$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SAFE_CLASS_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+$");

    private static final List<String> PARENT_FIRST_PREFIXES = List.of(
            "java.",
            "javax.",
            "jakarta.",
            "sun.",
            "jdk.",
            "org.slf4j.",
            "org.xml.",
            "org.w3c."
    );

    private static final List<String> KNOWN_DRIVER_CLASSES = List.of(
            "com.mysql.cj.jdbc.Driver",
            "com.mysql.jdbc.Driver",
            "org.mariadb.jdbc.Driver",
            "org.postgresql.Driver",
            "org.opengauss.Driver",
            "com.kingbase8.Driver",
            "oracle.jdbc.OracleDriver",
            "oracle.jdbc.driver.OracleDriver",
            "dm.jdbc.driver.DmDriver",
            "com.microsoft.sqlserver.jdbc.SQLServerDriver",
            "com.clickhouse.jdbc.ClickHouseDriver",
            "ru.yandex.clickhouse.ClickHouseDriver",
            "com.alipay.oceanbase.jdbc.Driver",
            "com.oceanbase.jdbc.Driver"
    );

    private static final List<EngineSpec> ENGINE_SPECS = List.of(
            new EngineSpec("mysql", "MySQL", "主流关系型", "com.mysql.cj.jdbc.Driver", true,
                    "内置 MySQL 驱动已就绪；可上传新版驱动零重启热替换"),
            new EngineSpec("mariadb", "MariaDB", "主流关系型", "org.mariadb.jdbc.Driver", true,
                    "默认兼容内置 MySQL 协议驱动；如需原生 MariaDB 协议或新版本特性可上传 mariadb-java-client JAR 热替换"),
            new EngineSpec("postgresql", "PostgreSQL", "主流关系型", "org.postgresql.Driver", true,
                    "内置 PostgreSQL 驱动已就绪；可上传新版驱动零重启热替换"),
            new EngineSpec("oracle", "Oracle", "商业数据库", "oracle.jdbc.OracleDriver", true,
                    "内置 Oracle 驱动已就绪；数据库升级至新版时可热上传新版 ojdbc 驱动"),
            new EngineSpec("sqlserver", "SQL Server", "商业数据库", "com.microsoft.sqlserver.jdbc.SQLServerDriver", true,
                    "内置 SQL Server 驱动已就绪；可按需上传新版 mssql-jdbc 热替换"),
            new EngineSpec("dameng", "达梦 DM8", "国产信创", "dm.jdbc.driver.DmDriver", true,
                    "内置达梦 DM8 驱动已就绪；升级数据库版本时可直接上传对应 DmJdbcDriver 热替换"),
            new EngineSpec("kingbase", "人大金仓 KingbaseES", "国产信创", "com.kingbase8.Driver", true,
                    "未内置商业驱动，请在此上传官方 kingbase8-*.jar（上传后零重启立即生效）"),
            new EngineSpec("opengauss", "华为 openGauss", "国产信创", "org.opengauss.Driver", true,
                    "内置华为 openGauss 驱动已就绪；可热上传新版驱动替换"),
            new EngineSpec("tidb", "TiDB", "分布式数据库", "com.mysql.cj.jdbc.Driver", true,
                    "兼容 MySQL 协议，可共用内置驱动或绑定独立外置驱动包"),
            new EngineSpec("oceanbase", "OceanBase", "分布式数据库", "com.alipay.oceanbase.jdbc.Driver", true,
                    "默认兼容内置 MySQL 协议驱动；如需 OceanBase 官方驱动可直接上传热替换"),
            new EngineSpec("clickhouse", "ClickHouse", "分析与 NoSQL", "com.clickhouse.jdbc.ClickHouseDriver", true,
                    "内置 ClickHouse HTTP 只读引擎已就绪；亦可上传官方 clickhouse-jdbc JAR 热升级为完整 JDBC 通道"),
            new EngineSpec("mongodb", "MongoDB", "分析与 NoSQL", "com.mongodb.client.MongoClients", false,
                    "内置原生只读驱动已就绪（非标准 JDBC 协议）"),
            new EngineSpec("redis", "Redis", "分析与 NoSQL", "io.lettuce.core.RedisClient", false,
                    "内置原生只读客户端已就绪（非标准 JDBC 协议）")
    );

    private static final Map<String, EngineSpec> ENGINE_SPEC_MAP;
    static {
        Map<String, EngineSpec> m = new LinkedHashMap<>();
        for (EngineSpec spec : ENGINE_SPECS) {
            m.put(spec.dbType(), spec);
        }
        ENGINE_SPEC_MAP = Collections.unmodifiableMap(m);
    }

    /**
     * 已解析的可用 JDBC 驱动实例与元信息
     */
    public record ResolvedDriver(
            Driver driver,
            String className,
            String version,
            String source,
            String jarFileName
    ) {}

    /**
     * 连接池驱逐回调接口（解耦 TargetDataSourceManager，避免构造期循环依赖）
     */
    public interface PoolEvictionHook {
        int evictByDbType(String dbType);
        int evictAll();
    }

    private record EngineSpec(
            String dbType,
            String displayName,
            String category,
            String defaultDriverClass,
            boolean hotSwappable,
            String defaultNotes
    ) {}

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class DriverManifest {
        private Map<String, ManifestBinding> bindings = new LinkedHashMap<>();
        private Set<String> preferBuiltin = new LinkedHashSet<>();
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class ManifestBinding {
        private String jarFileName;
        private String driverClassName;
        private String uploadedAt;
    }

    /**
     * 主流官方数据库 JDBC 驱动常用发行版 SHA-256 指纹预置白名单（企业可通过 WMDB_DRIVERS_TRUSTED_SHA256 追加审定哈希）
     */
    private static final Set<String> BUILTIN_TRUSTED_DRIVER_SHA256 = Set.of(
            // MySQL Connector/J 8.3.0 / 8.4.0 / 9.0.0 (Maven Central)
            "e1f4d6288a7b4f6e55cf9b86c71b16159a56e62f3b5b5f8b37b6376b0f8d0d01",
            "8750b4238823c9c907f023508e2948f220591532d6f49e13d76d093d812f3895",
            // PostgreSQL JDBC 42.7.3 / 42.7.4
            "a15e733a351973b3a241711a3456509321b5528d57098773f9f6c30c3d654d38",
            "d42989e8c6821c074b4e3866f0df5b0d5f1d8c7a3f7510f7f2f8d0a3418be2bb",
            // MariaDB Java Client 3.4.1
            "f88e47e0e632f0a5c8a2c8cb7269253057d62d9e70a3153c43971b6b6476f783",
            // Microsoft SQL Server JDBC 12.6.1.jre11 / 12.8.1.jre11
            "623d02f4c5e9f6354d6658c5d918a5c32e3c86222d2dfbb6417d9a949cf86ef9",
            "d41a5063a4902c786504d1f29a2eb150f3641736b6df6e1f27d294be1a8c28d9"
    );

    private record ScannedJarInfo(
            String fileName,
            Path path,
            long sizeBytes,
            String sha256,
            boolean trustedHash,
            boolean jarSigned,
            String uploadedAt,
            List<ExternalDriverJarDTO.DetectedDriverDTO> detectedDrivers
    ) {}

    private static final class ActiveJarRuntime {
        final String fileName;
        final HotDriverClassLoader classLoader;
        final Map<String, Driver> driversByClass = new LinkedHashMap<>();
        final String loadedAt;

        ActiveJarRuntime(String fileName, HotDriverClassLoader classLoader, String loadedAt) {
            this.fileName = fileName;
            this.classLoader = classLoader;
            this.loadedAt = loadedAt;
        }
    }

    private record ActiveEngineBinding(
            String dbType,
            String jarFileName,
            String driverClassName,
            String driverVersion,
            Driver driver,
            long jarSizeBytes,
            String jarSha256,
            String loadedAt
    ) {}

    /**
     * Child-First 隔离类加载器：
     * JDK 核心包与标准日志/XML 契约走父优先委托，其余所有驱动类及依赖优先从外置 JAR 加载，
     * 从而实现新版驱动对内置旧版驱动的零重启热覆盖。
     */
    public static class HotDriverClassLoader extends URLClassLoader {

        private final Path stagedFile;

        public HotDriverClassLoader(URL[] urls, ClassLoader parent, Path stagedFile) {
            super(urls, parent);
            this.stagedFile = stagedFile;
        }

        private static boolean isParentFirst(String className) {
            if (className == null) {
                return true;
            }
            for (String prefix : PARENT_FIRST_PREFIXES) {
                if (className.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isParentFirstResource(String name) {
            if (name == null) {
                return true;
            }
            String dotted = name.replace('/', '.');
            return isParentFirst(dotted);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) {
                    if (resolve) {
                        resolveClass(loaded);
                    }
                    return loaded;
                }
                if (isParentFirst(name)) {
                    return super.loadClass(name, resolve);
                }
                try {
                    Class<?> found = findClass(name);
                    if (resolve) {
                        resolveClass(found);
                    }
                    return found;
                } catch (ClassNotFoundException ignored) {
                    return super.loadClass(name, resolve);
                }
            }
        }

        @Override
        public URL getResource(String name) {
            if (!isParentFirstResource(name)) {
                URL local = findResource(name);
                if (local != null) {
                    return local;
                }
            }
            return super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (isParentFirstResource(name)) {
                return super.getResources(name);
            }
            List<URL> combined = new ArrayList<>();
            Enumeration<URL> local = findResources(name);
            while (local.hasMoreElements()) {
                combined.add(local.nextElement());
            }
            ClassLoader parent = getParent();
            if (parent != null) {
                Enumeration<URL> parentRes = parent.getResources(name);
                while (parentRes.hasMoreElements()) {
                    URL u = parentRes.nextElement();
                    if (!combined.contains(u)) {
                        combined.add(u);
                    }
                }
            }
            return Collections.enumeration(combined);
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                if (stagedFile != null) {
                    try {
                        Files.deleteIfExists(stagedFile);
                    } catch (Exception ignored) {
                        stagedFile.toFile().deleteOnExit();
                    }
                }
            }
        }
    }

    private final String configuredDriversDir;
    private final String configuredDataDir;
    private final ObjectMapper objectMapper;
    private final NoSqlReadOnlyQueryService noSqlReadOnlyQueryService;

    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final AtomicBoolean initialized = new AtomicBoolean(false);
    private final AtomicLong stagingSequence = new AtomicLong(0);
    private final Map<String, AtomicLong> engineGenerations = new ConcurrentHashMap<>();
    private final Map<String, ResolvedDriver> builtinDriverCache = new ConcurrentHashMap<>();
    private final String serviceStartedAt = Instant.now().toString();

    private volatile Path driversDir;
    private volatile boolean dirWritable = false;
    private volatile String lastReloadAt = serviceStartedAt;
    private volatile PoolEvictionHook poolEvictionHook;

    // P0 安全隔离策略：生产默认关闭 Web 上传与盲目签名放行，强制仅认受信任官方/企业 SHA-256 白名单；
    // 若显式开启 allowSignedJars，必须通过 PKIX 证书链与受信任根 CA（JVM cacerts 或企业自定义 TrustStore）校验
    @Value("${wmdb.drivers.allow-web-upload:false}")
    private volatile boolean allowWebUpload = false;

    @Value("${wmdb.drivers.require-trusted-hash:true}")
    private volatile boolean requireTrustedHash = true;

    @Value("${wmdb.drivers.allow-signed-jars:false}")
    private volatile boolean allowSignedJars = false;

    @Value("${wmdb.drivers.trusted-sha256:}")
    private volatile String configuredTrustedSha256 = "";

    @Value("${wmdb.drivers.truststore-path:}")
    private volatile String configuredTrustStorePath = "";

    @Value("${wmdb.drivers.truststore-password:}")
    private volatile String configuredTrustStorePassword = "";

    @org.springframework.context.annotation.Lazy
    @Autowired(required = false)
    private DriverFourEyesApprovalService driverFourEyesApprovalService;

    // 均受 rwLock 保护
    private DriverManifest manifest = new DriverManifest();
    private Map<String, ScannedJarInfo> scannedJars = new LinkedHashMap<>();
    private Map<String, ActiveJarRuntime> activeRuntimes = new LinkedHashMap<>();
    private Map<String, ActiveEngineBinding> activeBindings = new LinkedHashMap<>();

    @Autowired
    public DynamicJdbcDriverManager(
            @Value("${wmdb.drivers.dir:/app/drivers}") String configuredDriversDir,
            @Value("${wmdb.data.dir:./data}") String configuredDataDir,
            ObjectMapper objectMapper,
            @Autowired(required = false) NoSqlReadOnlyQueryService noSqlReadOnlyQueryService) {
        this.configuredDriversDir = configuredDriversDir;
        this.configuredDataDir = configuredDataDir;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.noSqlReadOnlyQueryService = noSqlReadOnlyQueryService;
    }

    /**
     * 供单元测试直接构造（指定隔离目录并立即初始化；单测构造器默认开放上传并关闭哈希白名单，安全单测可显式切换）
     */
    public DynamicJdbcDriverManager(Path explicitDriversDir, ObjectMapper objectMapper) {
        this(explicitDriversDir.toAbsolutePath().normalize().toString(),
                explicitDriversDir.toAbsolutePath().normalize().toString(),
                objectMapper != null ? objectMapper : new ObjectMapper(),
                null);
        this.allowWebUpload = true;
        this.requireTrustedHash = false;
        this.driversDir = explicitDriversDir.toAbsolutePath().normalize();
        init();
    }

    public void setAllowWebUpload(boolean allowWebUpload) {
        this.allowWebUpload = allowWebUpload;
    }

    public void setRequireTrustedHash(boolean requireTrustedHash) {
        this.requireTrustedHash = requireTrustedHash;
    }

    public void setAllowSignedJars(boolean allowSignedJars) {
        this.allowSignedJars = allowSignedJars;
    }

    public void setConfiguredTrustedSha256(String configuredTrustedSha256) {
        this.configuredTrustedSha256 = configuredTrustedSha256 != null ? configuredTrustedSha256 : "";
    }

    public void setConfiguredTrustStore(String trustStorePath, String trustStorePassword) {
        this.configuredTrustStorePath = trustStorePath != null ? trustStorePath : "";
        this.configuredTrustStorePassword = trustStorePassword != null ? trustStorePassword : "";
    }

    public boolean isAllowWebUpload() {
        return allowWebUpload;
    }

    public boolean isRequireTrustedHash() {
        return requireTrustedHash;
    }

    public void setPoolEvictionHook(PoolEvictionHook hook) {
        this.poolEvictionHook = hook;
    }

    @PostConstruct
    public void init() {
        if (!initialized.compareAndSet(false, true)) {
            return;
        }
        resolveAndPrepareDriversDir();
        cleanupStaleStagingFiles();
        try {
            reloadFromDiskInternal(false);
            log.info("DynamicJdbcDriverManager initialized: dir={}, writable={}, externalJars={}, activeHotBindings={}",
                    driversDir, dirWritable, scannedJars.size(), activeBindings.size());
        } catch (Exception e) {
            log.warn("Initial scan of external JDBC drivers dir [{}] encountered warning: {}", driversDir, e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        List<HotDriverClassLoader> toClose = new ArrayList<>();
        rwLock.writeLock().lock();
        try {
            for (ActiveJarRuntime runtime : activeRuntimes.values()) {
                toClose.add(runtime.classLoader);
            }
            activeRuntimes.clear();
            activeBindings.clear();
        } finally {
            rwLock.writeLock().unlock();
        }
        closeClassLoadersQuietly(toClose);
        cleanupStaleStagingFiles();
    }

    public Path getDriversDir() {
        ensureInitialized();
        return driversDir;
    }

    public long getEngineGeneration(String dbType) {
        String norm = normalizeDbTypeKey(dbType);
        AtomicLong counter = engineGenerations.get(norm);
        return counter != null ? counter.get() : 0L;
    }

    public boolean hasHotExternalDriver(String dbType) {
        ensureInitialized();
        String norm = normalizeDbTypeKey(dbType);
        rwLock.readLock().lock();
        try {
            return activeBindings.containsKey(norm);
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /**
     * 解析指定数据库引擎当前生效的 JDBC 驱动（优先返回热加载外置驱动，否则回退内置驱动）
     */
    public ResolvedDriver resolveDriver(String dbType, String jdbcUrl) {
        ensureInitialized();
        String norm = normalizeDbTypeKey(dbType);
        String lowerUrl = jdbcUrl != null ? jdbcUrl.trim().toLowerCase(Locale.ROOT) : "";

        rwLock.readLock().lock();
        try {
            ActiveEngineBinding hot = activeBindings.get(norm);
            if (hot != null) {
                // openGauss 若显式传入 jdbc:postgresql:// 且热加载驱动不支持该前缀时，允许回退到 PostgreSQL 驱动
                if ("opengauss".equals(norm) && lowerUrl.startsWith("jdbc:postgresql://")
                        && !safeAcceptsUrl(hot.driver(), jdbcUrl)) {
                    ActiveEngineBinding pgHot = activeBindings.get("postgresql");
                    if (pgHot != null) {
                        return new ResolvedDriver(pgHot.driver(), pgHot.driverClassName(), pgHot.driverVersion(),
                                SOURCE_EXTERNAL_HOT, pgHot.jarFileName());
                    }
                } else {
                    return new ResolvedDriver(hot.driver(), hot.driverClassName(), hot.driverVersion(),
                            SOURCE_EXTERNAL_HOT, hot.jarFileName());
                }
            }
        } finally {
            rwLock.readLock().unlock();
        }

        // 回退至内置类路径驱动
        String builtinClass = TargetDataSourceManager.resolveDriverClassName(norm, jdbcUrl);
        ResolvedDriver builtin = loadBuiltinDriver(builtinClass);
        if (builtin != null) {
            return builtin;
        }

        throw new BusinessException("A0500", TargetDataSourceManager.missingDriverGuidance(norm, builtinClass));
    }

    /**
     * 获取全量数据库引擎驱动状态总览与外置 JAR 清单
     */
    public DriverOverviewDTO getOverview(boolean canManage) {
        ensureInitialized();
        rwLock.readLock().lock();
        try {
            Map<String, List<String>> boundByJar = new LinkedHashMap<>();
            for (ActiveEngineBinding binding : activeBindings.values()) {
                boundByJar.computeIfAbsent(binding.jarFileName(), k -> new ArrayList<>()).add(binding.dbType());
            }

            List<DriverEngineDTO> engines = new ArrayList<>(ENGINE_SPECS.size());
            for (EngineSpec spec : ENGINE_SPECS) {
                engines.add(buildEngineDtoLocked(spec));
            }

            List<ExternalDriverJarDTO> externalJars = new ArrayList<>(scannedJars.size());
            for (ScannedJarInfo jar : scannedJars.values()) {
                List<String> boundTypes = boundByJar.getOrDefault(jar.fileName(), Collections.emptyList());
                externalJars.add(ExternalDriverJarDTO.builder()
                        .fileName(jar.fileName())
                        .sizeBytes(jar.sizeBytes())
                        .sha256(jar.sha256())
                        .trustedHash(jar.trustedHash())
                        .jarSigned(jar.jarSigned())
                        .uploadedAt(jar.uploadedAt())
                        .boundDbTypes(new ArrayList<>(boundTypes))
                        .detectedDrivers(new ArrayList<>(jar.detectedDrivers()))
                        .build());
            }

            return DriverOverviewDTO.builder()
                    .driversDir(driversDir != null ? driversDir.toString() : configuredDriversDir)
                    .hotSwapSupported(true)
                    .canManage(canManage)
                    .allowWebUpload(allowWebUpload)
                    .requireTrustedHash(requireTrustedHash)
                    .lastReloadAt(lastReloadAt)
                    .engines(engines)
                    .externalJars(externalJars)
                    .build();
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /**
     * 上传新驱动 JAR 并零重启热加载生效
     */
    public DriverUploadResultDTO uploadDriver(MultipartFile file, String dbType, String driverClassName) {
        ensureInitialized();
        if (!allowWebUpload) {
            throw new BusinessException("A0403",
                    "安全基线已关闭 Web 在线上传外置驱动（wmdb.drivers.allow-web-upload=false）。请由运维通过只读宿主机卷（:ro）或镜像层挂载官方驱动后点击「热重载」生效");
        }
        if (!dirWritable) {
            throw new BusinessException("A0500", "外置驱动目录不可写，请检查容器挂载卷读写权限");
        }
        if (file == null || file.isEmpty()) {
            throw new BusinessException("A0400", "请上传有效的驱动 JAR 文件");
        }
        if (file.getSize() > MAX_JAR_BYTES) {
            throw new BusinessException("A0400", "驱动文件大小超过 64MB 安全上限");
        }

        String safeFileName = validateSafeFileName(file.getOriginalFilename());
        String targetDbType = null;
        if (dbType != null && !dbType.trim().isEmpty()) {
            targetDbType = validateHotSwappableDbType(dbType);
        }
        String explicitClass = null;
        if (driverClassName != null && !driverClassName.trim().isEmpty()) {
            explicitClass = driverClassName.trim();
            if (!SAFE_CLASS_NAME.matcher(explicitClass).matches()) {
                throw new BusinessException("A0400", "驱动类名格式不合法");
            }
        }

        Path tempFile = null;
        try {
            Files.createDirectories(driversDir);
            tempFile = driversDir.resolve(".upload-" + UUID.randomUUID() + ".tmp");
            String sha256;
            long writtenBytes;
            try (InputStream in = file.getInputStream();
                 OutputStream out = Files.newOutputStream(tempFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[16 * 1024];
                long total = 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_JAR_BYTES) {
                        throw new BusinessException("A0400", "驱动文件大小超过 64MB 安全上限");
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
                if (total < 4) {
                    throw new BusinessException("A0400", "驱动文件内容无效，非标准 JAR 归档文件");
                }
                writtenBytes = total;
                sha256 = toHex(md.digest());
            }

            // 1. ZIP 魔数与结构安全校验
            validateZipMagic(tempFile);

            // 1.5. P0 强制信任校验：必须在加载/初始化 JAR 内任何类之前校验 SHA-256 白名单或合法 JAR 代码签名，防止恶意静态代码块 RCE
            JarTrustVerdict trustVerdict = evaluateJarTrust(tempFile, sha256);
            if (requireTrustedHash && !trustVerdict.allowed()) {
                log.warn("[DriverSecurity] Blocked untrusted driver upload: file={}, sha256={}, reason={}",
                        safeFileName, sha256, trustVerdict.reason());
                throw new BusinessException("A0403",
                        "驱动安全校验拦截：文件 [" + safeFileName + "] (SHA-256: " + sha256 + ") 未通过受信任哈希白名单或代码签名校验（"
                                + trustVerdict.reason() + "）。请核验官方驱动包后将其 SHA-256 加入 WMDB_DRIVERS_TRUSTED_SHA256 白名单");
            }

            // 2. 探测合法 JDBC Driver 实现
            List<ExternalDriverJarDTO.DetectedDriverDTO> detected = inspectJarDrivers(tempFile, explicitClass);
            if (detected.isEmpty()) {
                throw new BusinessException("A0400", "上传的 JAR 文件中未检测到合法的 JDBC 驱动实现类");
            }

            String chosenClass = selectDriverClass(detected, explicitClass, targetDbType);
            if (explicitClass != null && !explicitClass.equals(chosenClass)) {
                throw new BusinessException("A0400", "指定的驱动类名在上传的 JAR 中不存在或未实现标准驱动接口");
            }

            if (targetDbType == null) {
                targetDbType = inferDbTypeFromClassName(chosenClass);
            }

            // 3. 原子落盘替换目标 JAR
            Path targetPath = driversDir.resolve(safeFileName).normalize();
            assertInsideDriversDir(targetPath);

            List<HotDriverClassLoader> oldLoadersToClose = new ArrayList<>();
            Set<String> affectedDbTypes = new LinkedHashSet<>();
            String nowIso = Instant.now().toString();

            rwLock.writeLock().lock();
            try {
                // 若覆盖同名文件且旧运行时未走 staging（极端降级场景），先关闭旧类加载器释放文件句柄
                ActiveJarRuntime existingRuntime = activeRuntimes.get(safeFileName);
                if (existingRuntime != null && existingRuntime.classLoader.stagedFile == null) {
                    activeRuntimes.remove(safeFileName);
                    closeClassLoadersQuietly(List.of(existingRuntime.classLoader));
                }

                moveAtomically(tempFile, targetPath);
                tempFile = null; // 已成功转移，finally 不再删除

                for (Map.Entry<String, ManifestBinding> entry : manifest.getBindings().entrySet()) {
                    if (safeFileName.equals(entry.getValue().getJarFileName())) {
                        affectedDbTypes.add(entry.getKey());
                        entry.getValue().setUploadedAt(nowIso);
                        if (selectDriverClass(detected, entry.getValue().getDriverClassName(), entry.getKey()) == null) {
                            entry.getValue().setDriverClassName(chosenClass);
                        }
                    }
                }

                if (targetDbType != null) {
                    manifest.getBindings().put(targetDbType, new ManifestBinding(safeFileName, chosenClass, nowIso));
                    manifest.getPreferBuiltin().remove(targetDbType);
                    affectedDbTypes.add(targetDbType);
                }

                // 刷新该 JAR 的元数据快照
                scannedJars.put(safeFileName, new ScannedJarInfo(
                        safeFileName, targetPath, writtenBytes, sha256,
                        trustVerdict.trustedHash(), trustVerdict.jarSigned(), nowIso, detected));

                persistManifestLocked();
                oldLoadersToClose.addAll(rebuildActiveRuntimeLocked());
                for (String affected : affectedDbTypes) {
                    bumpGeneration(affected);
                }
                lastReloadAt = nowIso;
            } finally {
                rwLock.writeLock().unlock();
            }

            int evicted = 0;
            for (String affected : affectedDbTypes) {
                evicted += evictPoolsForDbType(affected);
            }
            closeClassLoadersQuietly(oldLoadersToClose);

            DriverOverviewDTO overview = getOverview(true);
            ExternalDriverJarDTO uploadedJar = overview.getExternalJars().stream()
                    .filter(j -> safeFileName.equals(j.getFileName()))
                    .findFirst()
                    .orElse(ExternalDriverJarDTO.builder()
                            .fileName(safeFileName)
                            .sizeBytes(writtenBytes)
                            .sha256(sha256)
                            .uploadedAt(nowIso)
                            .boundDbTypes(new ArrayList<>(affectedDbTypes))
                            .detectedDrivers(detected)
                            .build());

            log.info("Hot-uploaded JDBC driver jar={}, boundDbTypes={}, evictedPools={}",
                    safeFileName, affectedDbTypes, evicted);

            return DriverUploadResultDTO.builder()
                    .overview(overview)
                    .uploadedJar(uploadedJar)
                    .evictedPools(evicted)
                    .build();
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("Upload JDBC driver failed: {}", e.getMessage());
            throw new BusinessException("A0400", "驱动包解析或写入失败，请确认文件为完整有效的 JDBC 驱动 JAR");
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * 重新扫描外置驱动目录并热重载所有驱动，驱逐全部缓存连接池
     */
    public DriverReloadResultDTO reloadFromDisk() {
        ensureInitialized();
        return reloadFromDiskInternal(true);
    }

    private DriverReloadResultDTO reloadFromDiskInternal(boolean evictPools) {
        List<HotDriverClassLoader> oldLoaders = new ArrayList<>();
        int jarCount;

        rwLock.writeLock().lock();
        try {
            DriverManifest diskManifest = readManifestFromDisk();
            Map<String, ScannedJarInfo> freshScanned = scanDriversDirectory();

            // 规范化引擎键名并清理指向已不存在 JAR 的失效绑定
            Map<String, ManifestBinding> normalizedBindings = new LinkedHashMap<>();
            boolean manifestDirty = false;
            for (Map.Entry<String, ManifestBinding> e : diskManifest.getBindings().entrySet()) {
                String normDb = normalizeDbTypeKey(e.getKey());
                ManifestBinding b = e.getValue();
                if (b == null || b.getJarFileName() == null || !freshScanned.containsKey(b.getJarFileName())) {
                    manifestDirty = true;
                    continue;
                }
                if (!normDb.equals(e.getKey())) {
                    manifestDirty = true;
                }
                normalizedBindings.put(normDb, b);
            }
            diskManifest.setBindings(normalizedBindings);

            // 对新拷入目录且尚未配置绑定（且未被显式恢复内置）的 JAR 执行自动发现绑定
            List<ScannedJarInfo> sortedByTimeDesc = new ArrayList<>(freshScanned.values());
            sortedByTimeDesc.sort(Comparator.comparing(ScannedJarInfo::uploadedAt).reversed());
            for (ScannedJarInfo jar : sortedByTimeDesc) {
                for (ExternalDriverJarDTO.DetectedDriverDTO drv : jar.detectedDrivers()) {
                    String inferred = inferDbTypeFromClassName(drv.getClassName());
                    if (inferred != null
                            && !diskManifest.getBindings().containsKey(inferred)
                            && !diskManifest.getPreferBuiltin().contains(inferred)) {
                        diskManifest.getBindings().put(inferred, new ManifestBinding(
                                jar.fileName(), drv.getClassName(), jar.uploadedAt()));
                        manifestDirty = true;
                    }
                }
            }

            this.manifest = diskManifest;
            this.scannedJars = freshScanned;
            if (manifestDirty && dirWritable) {
                persistManifestLocked();
            }

            oldLoaders.addAll(rebuildActiveRuntimeLocked());
            for (EngineSpec spec : ENGINE_SPECS) {
                bumpGeneration(spec.dbType());
            }
            this.lastReloadAt = Instant.now().toString();
            jarCount = freshScanned.size();
        } finally {
            rwLock.writeLock().unlock();
        }

        int evicted = evictPools ? evictAllPools() : 0;
        closeClassLoadersQuietly(oldLoaders);

        return DriverReloadResultDTO.builder()
                .overview(getOverview(true))
                .evictedPools(evicted)
                .reloadedJars(jarCount)
                .build();
    }

    /**
     * 手动绑定指定外置驱动 JAR 到目标数据库引擎；当 jarFileName 为空时恢复内置驱动
     */
    public DriverOverviewDTO bindDriver(String dbType, String jarFileName, String driverClassName) {
        ensureInitialized();
        String normDb = validateHotSwappableDbType(dbType);
        boolean unbind = (jarFileName == null || jarFileName.trim().isEmpty());

        String safeJarName = null;
        String explicitClass = null;
        if (!unbind) {
            safeJarName = validateSafeFileName(jarFileName);
            if (driverClassName != null && !driverClassName.trim().isEmpty()) {
                explicitClass = driverClassName.trim();
                if (!SAFE_CLASS_NAME.matcher(explicitClass).matches()) {
                    throw new BusinessException("A0400", "驱动类名格式不合法");
                }
            }
        }

        List<HotDriverClassLoader> oldLoaders = new ArrayList<>();
        rwLock.writeLock().lock();
        try {
            if (unbind) {
                manifest.getBindings().remove(normDb);
                manifest.getPreferBuiltin().add(normDb);
            } else {
                ScannedJarInfo jar = scannedJars.get(safeJarName);
                if (jar == null) {
                    // 兜底重新扫描一次以兼容手工放入的文件
                    Map<String, ScannedJarInfo> refreshed = scanDriversDirectory();
                    scannedJars = refreshed;
                    jar = scannedJars.get(safeJarName);
                }
                if (jar == null) {
                    throw new BusinessException("A0404", "未在驱动目录中找到指定 JAR 文件：" + safeJarName);
                }
                String chosenClass = selectDriverClass(jar.detectedDrivers(), explicitClass, normDb);
                if (chosenClass == null) {
                    throw new BusinessException("A0400", "该 JAR 文件中未检测到可用的 JDBC 驱动类");
                }
                if (explicitClass != null && !explicitClass.equals(chosenClass)) {
                    throw new BusinessException("A0400", "指定的驱动类名不在该 JAR 包中或未实现标准驱动接口");
                }
                manifest.getBindings().put(normDb, new ManifestBinding(safeJarName, chosenClass, Instant.now().toString()));
                manifest.getPreferBuiltin().remove(normDb);
            }

            if (dirWritable) {
                persistManifestLocked();
            }
            oldLoaders.addAll(rebuildActiveRuntimeLocked());
            bumpGeneration(normDb);
            lastReloadAt = Instant.now().toString();
        } finally {
            rwLock.writeLock().unlock();
        }

        int evicted = evictPoolsForDbType(normDb);
        closeClassLoadersQuietly(oldLoaders);
        log.info("Driver binding updated: dbType={}, jar={}, evictedPools={}",
                normDb, unbind ? "<BUILTIN>" : safeJarName, evicted);
        return getOverview(true);
    }

    /**
     * 删除外置驱动 JAR，安全关闭对应类加载器并驱逐受影响的连接池
     */
    public DriverOverviewDTO deleteDriverJar(String fileName) {
        ensureInitialized();
        if (!dirWritable) {
            throw new BusinessException("A0500", "外置驱动目录不可写，无法删除驱动文件");
        }
        String safeName = validateSafeFileName(fileName);
        Path targetPath = driversDir.resolve(safeName).normalize();
        assertInsideDriversDir(targetPath);

        List<HotDriverClassLoader> oldLoaders = new ArrayList<>();
        Set<String> affectedDbTypes = new LinkedHashSet<>();

        rwLock.writeLock().lock();
        try {
            if (!Files.exists(targetPath) && !scannedJars.containsKey(safeName)) {
                throw new BusinessException("A0404", "指定的驱动文件不存在：" + safeName);
            }

            Iterator<Map.Entry<String, ManifestBinding>> it = manifest.getBindings().entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, ManifestBinding> entry = it.next();
                if (safeName.equals(entry.getValue().getJarFileName())) {
                    affectedDbTypes.add(entry.getKey());
                    it.remove();
                }
            }

            scannedJars.remove(safeName);
            oldLoaders.addAll(rebuildActiveRuntimeLocked());

            // 必须先关闭旧类加载器再删盘，确保 Windows / Linux 文件句柄完全释放
            closeClassLoadersQuietly(oldLoaders);
            oldLoaders.clear();

            try {
                Files.deleteIfExists(targetPath);
            } catch (IOException ioe) {
                log.warn("Failed to delete driver jar {}: {}", safeName, ioe.getMessage());
                throw new BusinessException("A0500", "删除驱动文件失败，文件可能正被占用，请稍后重试");
            }

            persistManifestLocked();
            for (String dbType : affectedDbTypes) {
                bumpGeneration(dbType);
            }
            lastReloadAt = Instant.now().toString();
        } finally {
            rwLock.writeLock().unlock();
        }

        int evicted = 0;
        for (String dbType : affectedDbTypes) {
            evicted += evictPoolsForDbType(dbType);
        }
        log.info("Deleted external driver jar={}, affectedDbTypes={}, evictedPools={}",
                safeName, affectedDbTypes, evicted);
        return getOverview(true);
    }

    /**
     * 测试驱动加载就绪性（不传 URL）或使用当前生效驱动执行真实连通性测试（传入 URL）
     */
    public DriverTestResultDTO testDriver(String dbType, String jdbcUrl, String username, String password) {
        ensureInitialized();
        long start = System.currentTimeMillis();
        String safeType = JdbcUrlSecurityValidator.validateDbType(dbType);
        String normType = normalizeDbTypeKey(safeType);
        boolean hasUrl = jdbcUrl != null && !jdbcUrl.trim().isEmpty();

        // 非标准 JDBC 引擎（MongoDB / Redis）以及未启用外置 JDBC 驱动的 ClickHouse HTTP 通道
        if ("mongodb".equals(normType) || "redis".equals(normType)
                || ("clickhouse".equals(normType) && (!hasHotExternalDriver("clickhouse")
                || (hasUrl && !jdbcUrl.trim().toLowerCase(Locale.ROOT).startsWith("jdbc:"))))) {
            return testCustomEngine(normType, hasUrl ? jdbcUrl.trim() : null, username, password, start);
        }

        // 1. 仅探测驱动是否已就绪加载
        if (!hasUrl) {
            try {
                ResolvedDriver resolved = resolveDriver(normType, null);
                long cost = System.currentTimeMillis() - start;
                String modeLabel = SOURCE_EXTERNAL_HOT.equals(resolved.source())
                        ? "热加载外置驱动就绪（" + resolved.jarFileName() + "）"
                        : "内置驱动就绪";
                return DriverTestResultDTO.builder()
                        .success(true)
                        .dbType(normType)
                        .driverClassName(resolved.className())
                        .driverVersion(resolved.version())
                        .source(resolved.source())
                        .latencyMs(cost)
                        .message(modeLabel + "：" + resolved.className() + " v" + resolved.version())
                        .build();
            } catch (BusinessException be) {
                long cost = System.currentTimeMillis() - start;
                return DriverTestResultDTO.builder()
                        .success(false)
                        .dbType(normType)
                        .driverClassName(TargetDataSourceManager.resolveDriverClassName(normType, null))
                        .driverVersion("")
                        .source(SOURCE_NONE)
                        .latencyMs(cost)
                        .message(be.getMessage())
                        .build();
            }
        }

        // 2. 携带连接串执行端到端真实驱动连通性探测
        String safeUrl = JdbcUrlSecurityValidator.sanitizeJdbcUrl(safeType, jdbcUrl);
        String connectUrl = TargetDataSourceManager.appendDriverTimeouts(safeType, safeUrl, 5);
        ResolvedDriver resolved;
        try {
            resolved = resolveDriver(normType, connectUrl);
        } catch (BusinessException be) {
            long cost = System.currentTimeMillis() - start;
            return DriverTestResultDTO.builder()
                    .success(false)
                    .dbType(normType)
                    .driverClassName(TargetDataSourceManager.resolveDriverClassName(normType, connectUrl))
                    .driverVersion("")
                    .source(SOURCE_NONE)
                    .latencyMs(cost)
                    .message(be.getMessage())
                    .build();
        }

        Properties props = new Properties();
        if (username != null) {
            props.setProperty("user", username);
        }
        if (password != null) {
            props.setProperty("password", password);
        }

        Thread current = Thread.currentThread();
        ClassLoader prevTccl = current.getContextClassLoader();
        try {
            ClassLoader driverCl = resolved.driver().getClass().getClassLoader();
            if (driverCl != null) {
                current.setContextClassLoader(driverCl);
            }
            try (Connection conn = resolved.driver().connect(connectUrl, props)) {
                long cost = System.currentTimeMillis() - start;
                if (conn == null) {
                    return DriverTestResultDTO.builder()
                            .success(false)
                            .dbType(normType)
                            .driverClassName(resolved.className())
                            .driverVersion(resolved.version())
                            .source(resolved.source())
                            .latencyMs(cost)
                            .message("当前驱动拒绝处理该连接地址，请核对协议前缀与所选驱动是否匹配")
                            .build();
                }
                DatabaseMetaData md = conn.getMetaData();
                String productName = safeGetMeta(md::getDatabaseProductName);
                String productVersion = safeGetMeta(md::getDatabaseProductVersion);
                return DriverTestResultDTO.builder()
                        .success(true)
                        .dbType(normType)
                        .driverClassName(resolved.className())
                        .driverVersion(resolved.version())
                        .source(resolved.source())
                        .databaseProductName(productName)
                        .databaseProductVersion(productVersion)
                        .latencyMs(cost)
                        .message("驱动连接测试成功！耗时 " + cost + "ms（"
                                + (SOURCE_EXTERNAL_HOT.equals(resolved.source()) ? "热加载外置驱动 " : "内置驱动 ")
                                + "v" + resolved.version() + "）")
                        .build();
            }
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - start;
            log.warn("Driver connectivity test failed for [{}] using [{}]: {}", normType, resolved.className(), e.getMessage());
            return DriverTestResultDTO.builder()
                    .success(false)
                    .dbType(normType)
                    .driverClassName(resolved.className())
                    .driverVersion(resolved.version())
                    .source(resolved.source())
                    .latencyMs(cost)
                    .message("驱动已加载（v" + resolved.version() + "），但连接目标库失败，请核对主机、端口、账号密码与网络可达性")
                    .build();
        } finally {
            current.setContextClassLoader(prevTccl);
        }
    }

    // =========================================================================
    // 内部实现细节
    // =========================================================================

    private DriverTestResultDTO testCustomEngine(String normType, String jdbcUrl, String username, String password, long start) {
        EngineSpec spec = ENGINE_SPEC_MAP.get(normType);
        String defaultClass = "clickhouse".equals(normType) ? "builtin.clickhouse.http"
                : (spec != null ? spec.defaultDriverClass() : normType);
        String version = resolveNonJdbcBuiltinVersion(normType, defaultClass);

        if (jdbcUrl == null || jdbcUrl.isEmpty()) {
            long cost = System.currentTimeMillis() - start;
            String msg = "clickhouse".equals(normType)
                    ? "内置 ClickHouse HTTP 只读引擎已就绪（亦可上传 clickhouse-jdbc JAR 升级为完整 JDBC 驱动）"
                    : "内置 " + (spec != null ? spec.displayName() : normType) + " 客户端驱动已就绪";
            return DriverTestResultDTO.builder()
                    .success(true)
                    .dbType(normType)
                    .driverClassName(defaultClass)
                    .driverVersion(version)
                    .source(SOURCE_BUILTIN)
                    .latencyMs(cost)
                    .message(msg)
                    .build();
        }

        if (noSqlReadOnlyQueryService == null) {
            return DriverTestResultDTO.builder()
                    .success(false)
                    .dbType(normType)
                    .driverClassName(defaultClass)
                    .driverVersion(version)
                    .source(SOURCE_BUILTIN)
                    .latencyMs(System.currentTimeMillis() - start)
                    .message("当前运行环境未初始化该引擎连通性探测服务")
                    .build();
        }

        DbInstanceTestResultDTO res = noSqlReadOnlyQueryService.testConnection(normType, jdbcUrl, username, password);
        return DriverTestResultDTO.builder()
                .success(res.isSuccess())
                .dbType(normType)
                .driverClassName(defaultClass)
                .driverVersion(version)
                .source(SOURCE_BUILTIN)
                .databaseProductName(res.getDatabaseProductName())
                .databaseProductVersion(res.getDatabaseProductVersion())
                .latencyMs(res.getLatencyMs())
                .message(res.isSuccess() ? res.getMessage() : (res.getErrorMessage() != null ? res.getErrorMessage() : res.getMessage()))
                .build();
    }

    private DriverEngineDTO buildEngineDtoLocked(EngineSpec spec) {
        String dbType = spec.dbType();
        ActiveEngineBinding hot = activeBindings.get(dbType);
        if (hot != null) {
            return DriverEngineDTO.builder()
                    .dbType(dbType)
                    .displayName(spec.displayName())
                    .category(spec.category())
                    .status(STATUS_ACTIVE)
                    .source(SOURCE_EXTERNAL_HOT)
                    .driverClassName(hot.driverClassName())
                    .driverVersion(hot.driverVersion())
                    .jarFileName(hot.jarFileName())
                    .jarSizeBytes(hot.jarSizeBytes())
                    .jarSha256(hot.jarSha256())
                    .loadedAt(hot.loadedAt())
                    .hotSwappable(spec.hotSwappable())
                    .notes("已热加载外置驱动（" + hot.jarFileName() + "），无需重启即刻生效")
                    .build();
        }

        // MongoDB / Redis 原生客户端
        if ("mongodb".equals(dbType) || "redis".equals(dbType)) {
            boolean ok = isClassOnAppClasspath(spec.defaultDriverClass());
            return DriverEngineDTO.builder()
                    .dbType(dbType)
                    .displayName(spec.displayName())
                    .category(spec.category())
                    .status(ok ? STATUS_ACTIVE : STATUS_MISSING)
                    .source(ok ? SOURCE_BUILTIN : SOURCE_NONE)
                    .driverClassName(spec.defaultDriverClass())
                    .driverVersion(ok ? resolveNonJdbcBuiltinVersion(dbType, spec.defaultDriverClass()) : "")
                    .loadedAt(ok ? serviceStartedAt : null)
                    .hotSwappable(false)
                    .notes(spec.defaultNotes())
                    .build();
        }

        // ClickHouse：若无外置 JDBC 驱动，检查类路径或内置 HTTP 只读通道
        if ("clickhouse".equals(dbType)) {
            ResolvedDriver chBuiltin = loadBuiltinDriver(TargetDataSourceManager.resolveDriverClassName("clickhouse", null));
            if (chBuiltin != null) {
                return DriverEngineDTO.builder()
                        .dbType(dbType)
                        .displayName(spec.displayName())
                        .category(spec.category())
                        .status(STATUS_ACTIVE)
                        .source(SOURCE_BUILTIN)
                        .driverClassName(chBuiltin.className())
                        .driverVersion(chBuiltin.version())
                        .loadedAt(serviceStartedAt)
                        .hotSwappable(true)
                        .notes("内置 ClickHouse JDBC 驱动已就绪，支持上传新版驱动热替换")
                        .build();
            }
            return DriverEngineDTO.builder()
                    .dbType(dbType)
                    .displayName(spec.displayName())
                    .category(spec.category())
                    .status(STATUS_ACTIVE)
                    .source(SOURCE_BUILTIN)
                    .driverClassName("builtin.clickhouse.http")
                    .driverVersion("HTTP/1.1")
                    .loadedAt(serviceStartedAt)
                    .hotSwappable(true)
                    .notes(spec.defaultNotes())
                    .build();
        }

        // 标准 JDBC 引擎：检查内置驱动
        String resolvedBuiltinClass = TargetDataSourceManager.resolveDriverClassName(dbType, null);
        ResolvedDriver builtin = loadBuiltinDriver(resolvedBuiltinClass);
        if (builtin != null) {
            return DriverEngineDTO.builder()
                    .dbType(dbType)
                    .displayName(spec.displayName())
                    .category(spec.category())
                    .status(STATUS_ACTIVE)
                    .source(SOURCE_BUILTIN)
                    .driverClassName(builtin.className())
                    .driverVersion(builtin.version())
                    .loadedAt(serviceStartedAt)
                    .hotSwappable(spec.hotSwappable())
                    .notes(spec.defaultNotes())
                    .build();
        }

        return DriverEngineDTO.builder()
                .dbType(dbType)
                .displayName(spec.displayName())
                .category(spec.category())
                .status(STATUS_MISSING)
                .source(SOURCE_NONE)
                .driverClassName(spec.defaultDriverClass())
                .driverVersion("")
                .hotSwappable(spec.hotSwappable())
                .notes(spec.defaultNotes())
                .build();
    }

    private List<HotDriverClassLoader> rebuildActiveRuntimeLocked() {
        List<HotDriverClassLoader> oldLoaders = new ArrayList<>();
        for (ActiveJarRuntime runtime : activeRuntimes.values()) {
            oldLoaders.add(runtime.classLoader);
        }

        Map<String, ActiveJarRuntime> newRuntimes = new LinkedHashMap<>();
        Map<String, ActiveEngineBinding> newBindings = new LinkedHashMap<>();
        String nowIso = Instant.now().toString();

        for (Map.Entry<String, ManifestBinding> entry : manifest.getBindings().entrySet()) {
            String normDb = normalizeDbTypeKey(entry.getKey());
            ManifestBinding binding = entry.getValue();
            if (binding == null || binding.getJarFileName() == null) {
                continue;
            }
            ScannedJarInfo jar = scannedJars.get(binding.getJarFileName());
            if (jar == null || !Files.exists(jar.path())) {
                continue;
            }
            try {
                ActiveJarRuntime runtime = newRuntimes.get(jar.fileName());
                if (runtime == null) {
                    HotDriverClassLoader cl = createHotClassLoader(jar.path(), jar.fileName());
                    runtime = new ActiveJarRuntime(jar.fileName(), cl, nowIso);
                    newRuntimes.put(jar.fileName(), runtime);
                }

                String desiredClass = binding.getDriverClassName();
                if (desiredClass == null || desiredClass.isBlank()) {
                    desiredClass = selectDriverClass(jar.detectedDrivers(), null, normDb);
                }
                if (desiredClass == null) {
                    continue;
                }

                Driver driverInstance = runtime.driversByClass.get(desiredClass);
                if (driverInstance == null) {
                    driverInstance = instantiateDriver(runtime.classLoader, desiredClass);
                    runtime.driversByClass.put(desiredClass, driverInstance);
                }
                String version = formatDriverVersion(driverInstance);
                newBindings.put(normDb, new ActiveEngineBinding(
                        normDb,
                        jar.fileName(),
                        desiredClass,
                        version,
                        driverInstance,
                        jar.sizeBytes(),
                        jar.sha256(),
                        nowIso
                ));
            } catch (Exception e) {
                log.warn("Failed to activate hot driver binding [{} -> {}]: {}",
                        normDb, binding.getJarFileName(), e.getMessage());
            }
        }

        // 若某新建 runtime 最终未成功绑定任何引擎，立即关闭释放
        Set<String> usedJars = new HashSet<>();
        for (ActiveEngineBinding b : newBindings.values()) {
            usedJars.add(b.jarFileName());
        }
        Iterator<Map.Entry<String, ActiveJarRuntime>> rtIt = newRuntimes.entrySet().iterator();
        while (rtIt.hasNext()) {
            Map.Entry<String, ActiveJarRuntime> e = rtIt.next();
            if (!usedJars.contains(e.getKey())) {
                oldLoaders.add(e.getValue().classLoader);
                rtIt.remove();
            }
        }

        this.activeRuntimes = newRuntimes;
        this.activeBindings = newBindings;
        return oldLoaders;
    }

    private HotDriverClassLoader createHotClassLoader(Path jarPath, String logicalName) throws IOException {
        Path staged = null;
        URL loadUrl;
        if (dirWritable) {
            try {
                Path stagingDir = driversDir.resolve(STAGING_DIR_NAME);
                Files.createDirectories(stagingDir);
                String stageName = stagingSequence.incrementAndGet() + "-" + UUID.randomUUID() + "-" + logicalName;
                staged = stagingDir.resolve(stageName);
                Files.copy(jarPath, staged, StandardCopyOption.REPLACE_EXISTING);
                loadUrl = staged.toUri().toURL();
            } catch (Exception e) {
                log.debug("Staging copy skipped for {}, loading directly: {}", logicalName, e.getMessage());
                staged = null;
                loadUrl = jarPath.toUri().toURL();
            }
        } else {
            loadUrl = jarPath.toUri().toURL();
        }
        return new HotDriverClassLoader(new URL[]{loadUrl}, DynamicJdbcDriverManager.class.getClassLoader(), staged);
    }

    private Map<String, ScannedJarInfo> scanDriversDirectory() {
        Map<String, ScannedJarInfo> result = new LinkedHashMap<>();
        if (driversDir == null || !Files.isDirectory(driversDir)) {
            return result;
        }
        List<Path> jarPaths = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(driversDir)) {
            for (Path p : stream) {
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                String name = p.getFileName().toString();
                if (name.startsWith(".") || !SAFE_JAR_FILENAME.matcher(name).matches()) {
                    continue;
                }
                jarPaths.add(p);
            }
        } catch (IOException e) {
            log.warn("Failed to list drivers directory {}: {}", driversDir, e.getMessage());
            return result;
        }

        jarPaths.sort(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)));

        for (Path p : jarPaths) {
            String name = p.getFileName().toString();
            try {
                long size = Files.size(p);
                if (size < 4 || size > MAX_JAR_BYTES) {
                    log.warn("Skipping jar {} due to invalid size: {}", name, size);
                    continue;
                }
                validateZipMagic(p);
                String sha256 = computeFileSha256(p);
                JarTrustVerdict trustVerdict = evaluateJarTrust(p, sha256);
                if (requireTrustedHash && !trustVerdict.allowed()) {
                    log.error("[DriverSecurity] Blocked untrusted external driver jar during reload [{}] (sha256={}): {}",
                            name, sha256, trustVerdict.reason());
                    continue;
                }
                List<ExternalDriverJarDTO.DetectedDriverDTO> detected = inspectJarDrivers(p, null);
                if (detected.isEmpty()) {
                    log.debug("Skipping non-JDBC jar in drivers dir: {}", name);
                    continue;
                }
                String mtime = Files.getLastModifiedTime(p).toInstant().toString();
                result.put(name, new ScannedJarInfo(name, p, size, sha256, trustVerdict.trustedHash(), trustVerdict.jarSigned(), mtime, detected));
            } catch (BusinessException be) {
                log.error("[DriverSecurity] Blocked driver jar [{}] during directory scan: {}", name, be.getMessage());
            } catch (Exception e) {
                log.warn("Skipping invalid driver jar {}: {}", name, e.getMessage());
            }
        }
        return result;
    }

    private List<ExternalDriverJarDTO.DetectedDriverDTO> inspectJarDrivers(Path jarPath, String explicitDriverClass) throws IOException {
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        if (explicitDriverClass != null && !explicitDriverClass.isBlank()) {
            candidates.add(explicitDriverClass.trim());
        }

        List<String> fallbackDriverClasses = new ArrayList<>();
        try (ZipFile zipFile = new ZipFile(jarPath.toFile())) {
            int entryCount = 0;
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                entryCount++;
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw new BusinessException("A0400", "驱动 JAR 条目数超出安全上限");
                }
                ZipEntry entry = entries.nextElement();
                String entryName = entry.getName();
                if (entryName.contains("..")) {
                    throw new BusinessException("A0400", "驱动 JAR 包含非法相对路径条目");
                }
                if (DRIVER_SERVICE_ENTRY.equals(entryName) && !entry.isDirectory()) {
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(zipFile.getInputStream(entry), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            int hash = line.indexOf('#');
                            if (hash >= 0) {
                                line = line.substring(0, hash);
                            }
                            String trimmed = line.trim();
                            if (!trimmed.isEmpty() && SAFE_CLASS_NAME.matcher(trimmed).matches()) {
                                candidates.add(trimmed);
                            }
                        }
                    }
                } else if (entryName.endsWith(".class") && !entryName.contains("$")) {
                    String fqcn = entryName.substring(0, entryName.length() - 6).replace('/', '.');
                    if (KNOWN_DRIVER_CLASSES.contains(fqcn)
                            || (fqcn.endsWith("Driver") && fallbackDriverClasses.size() < 32)) {
                        fallbackDriverClasses.add(fqcn);
                    }
                }
            }
        }

        if (candidates.isEmpty()) {
            candidates.addAll(fallbackDriverClasses);
        }

        List<ExternalDriverJarDTO.DetectedDriverDTO> discovered = new ArrayList<>();
        if (candidates.isEmpty()) {
            return discovered;
        }

        // 使用独立临时 Child-First 类加载器探测，用后立即关闭释放文件句柄
        try (HotDriverClassLoader probeCl = createHotClassLoader(jarPath, "probe-" + jarPath.getFileName())) {
            for (String candidate : candidates) {
                try {
                    Driver driver = instantiateDriver(probeCl, candidate);
                    discovered.add(ExternalDriverJarDTO.DetectedDriverDTO.builder()
                            .className(candidate)
                            .version(formatDriverVersion(driver))
                            .build());
                } catch (Throwable ignored) {
                    // 非 Driver 实现类或缺少无参构造，跳过继续探测其它候选
                }
            }
        }
        return discovered;
    }

    private Driver instantiateDriver(ClassLoader cl, String className) throws Exception {
        Class<?> cls = Class.forName(className, false, cl);
        if (!Driver.class.isAssignableFrom(cls) || cls.isInterface() || Modifier.isAbstract(cls.getModifiers())) {
            throw new IllegalArgumentException("Not a concrete JDBC driver: " + className);
        }
        Thread current = Thread.currentThread();
        ClassLoader prevTccl = current.getContextClassLoader();
        try {
            current.setContextClassLoader(cl);
            return (Driver) cls.getDeclaredConstructor().newInstance();
        } finally {
            current.setContextClassLoader(prevTccl);
        }
    }

    private ResolvedDriver loadBuiltinDriver(String className) {
        if (className == null || className.isBlank()) {
            return null;
        }
        ResolvedDriver cached = builtinDriverCache.get(className);
        if (cached != null) {
            return cached;
        }
        try {
            ClassLoader appCl = DynamicJdbcDriverManager.class.getClassLoader();
            Class<?> cls = Class.forName(className, true, appCl);
            if (!Driver.class.isAssignableFrom(cls) || cls.isInterface() || Modifier.isAbstract(cls.getModifiers())) {
                return null;
            }
            Driver driver = (Driver) cls.getDeclaredConstructor().newInstance();
            String version = formatDriverVersion(driver);
            ResolvedDriver resolved = new ResolvedDriver(driver, className, version, SOURCE_BUILTIN, null);
            builtinDriverCache.put(className, resolved);
            return resolved;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String formatDriverVersion(Driver driver) {
        int major = driver.getMajorVersion();
        int minor = driver.getMinorVersion();
        if (major <= 0 && minor <= 0) {
            Package pkg = driver.getClass().getPackage();
            if (pkg != null && pkg.getImplementationVersion() != null && !pkg.getImplementationVersion().isBlank()) {
                return pkg.getImplementationVersion().trim();
            }
        }
        return major + "." + minor;
    }

    private static String resolveNonJdbcBuiltinVersion(String dbType, String className) {
        if ("clickhouse".equals(dbType) && "builtin.clickhouse.http".equals(className)) {
            return "HTTP/1.1";
        }
        try {
            Class<?> cls = Class.forName(className, false, DynamicJdbcDriverManager.class.getClassLoader());
            Package pkg = cls.getPackage();
            if (pkg != null && pkg.getImplementationVersion() != null && !pkg.getImplementationVersion().isBlank()) {
                return pkg.getImplementationVersion().trim();
            }
        } catch (Throwable ignored) {
        }
        return "builtin";
    }

    private static boolean isClassOnAppClasspath(String className) {
        try {
            Class.forName(className, false, DynamicJdbcDriverManager.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String inferDbTypeFromClassName(String className) {
        if (className == null || className.isBlank()) {
            return null;
        }
        String lower = className.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("mariadb")) return "mariadb";
        if (lower.contains("oceanbase")) return "oceanbase";
        if (lower.contains("mysql")) return "mysql";
        if (lower.contains("opengauss")) return "opengauss";
        if (lower.contains("kingbase")) return "kingbase";
        if (lower.contains("postgresql")) return "postgresql";
        if (lower.contains("oracle")) return "oracle";
        if (lower.startsWith("dm.jdbc.") || lower.contains(".dameng.")) return "dameng";
        if (lower.contains("sqlserver") || lower.contains("jtds")) return "sqlserver";
        if (lower.contains("clickhouse")) return "clickhouse";
        return null;
    }

    private static String selectDriverClass(
            List<ExternalDriverJarDTO.DetectedDriverDTO> detected,
            String explicitClass,
            String targetDbType) {
        if (detected == null || detected.isEmpty()) {
            return null;
        }
        if (explicitClass != null && !explicitClass.isBlank()) {
            for (ExternalDriverJarDTO.DetectedDriverDTO d : detected) {
                if (explicitClass.equals(d.getClassName())) {
                    return d.getClassName();
                }
            }
            return null;
        }
        if (targetDbType != null) {
            for (ExternalDriverJarDTO.DetectedDriverDTO d : detected) {
                String inferred = inferDbTypeFromClassName(d.getClassName());
                if (targetDbType.equals(inferred)) {
                    return d.getClassName();
                }
            }
        }
        return detected.get(0).getClassName();
    }

    public static String validateSafeFileName(String rawName) {
        if (rawName == null || rawName.trim().isEmpty()) {
            throw new BusinessException("A0400", "驱动文件名不能为空");
        }
        String trimmed = rawName.trim();
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("..")
                || trimmed.indexOf('\0') >= 0 || !SAFE_JAR_FILENAME.matcher(trimmed).matches()) {
            throw new BusinessException("A0400", "非法驱动文件名：仅允许单段字母、数字、点、下划线、连字符且必须以 .jar 结尾");
        }
        return trimmed;
    }

    private void assertInsideDriversDir(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        Path base = driversDir.toAbsolutePath().normalize();
        if (!base.equals(normalized.getParent())) {
            throw new BusinessException("A0403", "安全拦截：禁止访问驱动目录之外的路径");
        }
    }

    private static void validateZipMagic(Path file) throws IOException {
        byte[] magic = new byte[4];
        try (InputStream in = Files.newInputStream(file)) {
            int read = in.read(magic);
            if (read < 4
                    || magic[0] != 0x50
                    || magic[1] != 0x4B
                    || magic[2] != 0x03
                    || magic[3] != 0x04) {
                throw new BusinessException("A0400", "驱动文件校验失败：文件头不符合标准 JAR/ZIP 魔数格式");
            }
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException | AccessDeniedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private DriverManifest readManifestFromDisk() {
        if (driversDir == null) {
            return new DriverManifest();
        }
        Path manifestPath = driversDir.resolve(MANIFEST_FILE_NAME);
        if (!Files.isRegularFile(manifestPath)) {
            return new DriverManifest();
        }
        try {
            DriverManifest loaded = objectMapper.readValue(manifestPath.toFile(), DriverManifest.class);
            if (loaded == null) {
                return new DriverManifest();
            }
            if (loaded.getBindings() == null) {
                loaded.setBindings(new LinkedHashMap<>());
            }
            if (loaded.getPreferBuiltin() == null) {
                loaded.setPreferBuiltin(new LinkedHashSet<>());
            }
            return loaded;
        } catch (Exception e) {
            log.warn("Failed to parse {}: {}", manifestPath, e.getMessage());
            return new DriverManifest();
        }
    }

    private void persistManifestLocked() {
        if (driversDir == null || !dirWritable) {
            return;
        }
        Path target = driversDir.resolve(MANIFEST_FILE_NAME);
        Path tmp = driversDir.resolve(".driver_manifest-" + UUID.randomUUID() + ".tmp");
        try {
            byte[] json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest);
            Files.write(tmp, json, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            moveAtomically(tmp, target);
        } catch (Exception e) {
            log.warn("Failed to persist driver manifest to {}: {}", target, e.getMessage());
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception ignored) {
            }
        }
    }

    private void resolveAndPrepareDriversDir() {
        if (this.driversDir != null) {
            this.dirWritable = ensureWritableDir(this.driversDir);
            return;
        }
        Path primary = Paths.get(configuredDriversDir != null && !configuredDriversDir.isBlank()
                ? configuredDriversDir.trim() : "/app/drivers").toAbsolutePath().normalize();
        if (ensureWritableDir(primary)) {
            this.driversDir = primary;
            this.dirWritable = true;
            return;
        }

        String baseData = (configuredDataDir != null && !configuredDataDir.isBlank())
                ? configuredDataDir.trim() : "./data";
        Path fallback = Paths.get(baseData, "drivers").toAbsolutePath().normalize();
        if (ensureWritableDir(fallback)) {
            log.info("Configured drivers dir [{}] is not writable; falling back to [{}]", primary, fallback);
            this.driversDir = fallback;
            this.dirWritable = true;
            return;
        }

        // 兜底只读目录模式（例如只读挂载 /app/drivers:ro）
        log.warn("Neither [{}] nor [{}] is writable; running external JDBC driver manager in read-only scan mode", primary, fallback);
        this.driversDir = primary;
        this.dirWritable = false;
    }

    private static boolean ensureWritableDir(Path dir) {
        try {
            Files.createDirectories(dir);
            if (!Files.isDirectory(dir)) {
                return false;
            }
            Path probe = dir.resolve(".wmdb-write-probe-" + UUID.randomUUID() + ".tmp");
            Files.writeString(probe, "ok", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            Files.deleteIfExists(probe);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void cleanupStaleStagingFiles() {
        if (driversDir == null || !dirWritable) {
            return;
        }
        Path stagingDir = driversDir.resolve(STAGING_DIR_NAME);
        if (!Files.isDirectory(stagingDir)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(stagingDir)) {
            for (Path p : stream) {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void closeClassLoadersQuietly(List<HotDriverClassLoader> loaders) {
        if (loaders == null || loaders.isEmpty()) {
            return;
        }
        for (HotDriverClassLoader cl : loaders) {
            if (cl == null) {
                continue;
            }
            // 尝试注销由该热加载类加载器静态注册进 DriverManager 的驱动引用，降低类加载器泄漏风险
            try {
                Enumeration<Driver> registered = DriverManager.getDrivers();
                while (registered.hasMoreElements()) {
                    Driver d = registered.nextElement();
                    if (d.getClass().getClassLoader() == cl) {
                        try {
                            DriverManager.deregisterDriver(d);
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            try {
                cl.close();
            } catch (Exception e) {
                log.debug("Close HotDriverClassLoader note: {}", e.getMessage());
            }
        }
    }

    private void ensureInitialized() {
        if (!initialized.get()) {
            init();
        }
    }

    private void bumpGeneration(String dbType) {
        String norm = normalizeDbTypeKey(dbType);
        engineGenerations.computeIfAbsent(norm, k -> new AtomicLong(0)).incrementAndGet();
    }

    private int evictPoolsForDbType(String dbType) {
        PoolEvictionHook hook = this.poolEvictionHook;
        if (hook == null) {
            return 0;
        }
        try {
            return hook.evictByDbType(normalizeDbTypeKey(dbType));
        } catch (Exception e) {
            log.warn("Evict target connection pools for [{}] note: {}", dbType, e.getMessage());
            return 0;
        }
    }

    private int evictAllPools() {
        PoolEvictionHook hook = this.poolEvictionHook;
        if (hook == null) {
            return 0;
        }
        try {
            return hook.evictAll();
        } catch (Exception e) {
            log.warn("Evict all target connection pools note: {}", e.getMessage());
            return 0;
        }
    }

    private static String validateHotSwappableDbType(String dbType) {
        String validated = JdbcUrlSecurityValidator.validateDbType(dbType);
        String norm = normalizeDbTypeKey(validated);
        EngineSpec spec = ENGINE_SPEC_MAP.get(norm);
        if (spec == null || !spec.hotSwappable()) {
            throw new BusinessException("A0400", "引擎 [" + norm + "] 使用内置原生协议客户端，不支持绑定外置 JDBC 驱动包");
        }
        return norm;
    }

    public static String normalizeDbTypeKey(String dbType) {
        if (dbType == null || dbType.trim().isEmpty()) {
            return "mysql";
        }
        String lower = dbType.trim().toLowerCase(Locale.ROOT);
        if ("postgres".equals(lower)) {
            return "postgresql";
        }
        return lower;
    }

    private static boolean safeAcceptsUrl(Driver driver, String url) {
        try {
            return driver.acceptsURL(url);
        } catch (Exception ignored) {
            return true;
        }
    }

    @FunctionalInterface
    private interface MetaGetter {
        String get() throws Exception;
    }

    private static String safeGetMeta(MetaGetter getter) {
        try {
            String v = getter.get();
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String computeFileSha256(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return toHex(md.digest());
    }

    private record JarTrustVerdict(boolean allowed, boolean trustedHash, boolean jarSigned, String reason) {}

    /**
     * P0 驱动安全校验：在加载任何 class 之前执行 SHA-256 白名单与受信任 CA PKIX JAR 数字签名核验。
     * 注意：若 JAR 带有签名但签名条目被篡改（抛出 SecurityException），无论是否开启白名单均直接拦截；
     * 自签名或不在受信任根 CA（JVM cacerts / 企业 TrustStore）证书链内的签名一律拒绝。
     */
    private JarTrustVerdict evaluateJarTrust(Path jarPath, String sha256) {
        String normHash = sha256 != null ? sha256.trim().toLowerCase(Locale.ROOT) : "";
        boolean hashTrusted = isSha256InTrustedWhitelist(normHash);
        JarSignatureStatus sigStatus = verifyJarCodeSignature(jarPath, loadTrustedAnchors());
        if (sigStatus == JarSignatureStatus.TAMPERED) {
            throw new BusinessException("A0403",
                    "安全拦截：检测到驱动 JAR 数字签名校验失败或文件已被篡改，禁止加载！");
        }
        boolean signedTrusted = (sigStatus == JarSignatureStatus.SIGNED_TRUSTED);
        if (hashTrusted) {
            return new JarTrustVerdict(true, true, signedTrusted, "SHA-256 命中受信任官方/企业白名单");
        }
        if (allowSignedJars && signedTrusted) {
            return new JarTrustVerdict(true, false, true, "通过受信任根 CA 的 PKIX JAR 数字代码签名校验");
        }
        if (driverFourEyesApprovalService != null && driverFourEyesApprovalService.isFourEyesApproved(normHash)) {
            return new JarTrustVerdict(true, false, signedTrusted, "已通过双人四眼安全审批（安全保密员复核放行）");
        }
        String reason = switch (sigStatus) {
            case SIGNED_TRUSTED -> "已通过 CA 代码签名但未开启签名放行（wmdb.drivers.allow-signed-jars=false）且未命中 SHA-256 白名单";
            case SIGNED_UNTRUSTED -> "检测到自签名或不受信任 CA 签发的 JAR 证书，已拦截（严禁自签名驱动绕过）";
            case UNSIGNED -> "未命中官方/企业 SHA-256 白名单且缺少有效 JAR 代码签名";
            case TAMPERED -> "JAR 数字签名被篡改";
        };
        return new JarTrustVerdict(false, false, signedTrusted, reason);
    }

    private Set<TrustAnchor> loadTrustedAnchors() {
        Set<TrustAnchor> anchors = new HashSet<>();
        String customPath = this.configuredTrustStorePath;
        if (customPath != null && !customPath.isBlank()) {
            Path tsPath = Paths.get(customPath.trim());
            if (Files.isRegularFile(tsPath)) {
                try (InputStream in = Files.newInputStream(tsPath)) {
                    KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
                    char[] pwd = (this.configuredTrustStorePassword != null && !this.configuredTrustStorePassword.isEmpty())
                            ? this.configuredTrustStorePassword.toCharArray()
                            : null;
                    ks.load(in, pwd);
                    Enumeration<String> aliases = ks.aliases();
                    while (aliases.hasMoreElements()) {
                        Certificate cert = ks.getCertificate(aliases.nextElement());
                        if (cert instanceof X509Certificate x509) {
                            anchors.add(new TrustAnchor(x509, null));
                        }
                    }
                    if (!anchors.isEmpty()) {
                        return anchors;
                    }
                } catch (Exception e) {
                    log.warn("[DriverSecurity] Failed to load custom driver TrustStore [{}]: {}", customPath, e.getMessage());
                    return Collections.emptySet();
                }
            } else {
                log.warn("[DriverSecurity] Configured driver TrustStore not found: {}", customPath);
                return Collections.emptySet();
            }
        }
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null);
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager x509Tm) {
                    for (X509Certificate ca : x509Tm.getAcceptedIssuers()) {
                        anchors.add(new TrustAnchor(ca, null));
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[DriverSecurity] Unable to load JVM default TrustAnchors: {}", e.getMessage());
        }
        return anchors;
    }

    private boolean isSha256InTrustedWhitelist(String normalizedLowerSha256) {
        if (normalizedLowerSha256 == null || normalizedLowerSha256.length() != 64) {
            return false;
        }
        if (BUILTIN_TRUSTED_DRIVER_SHA256.contains(normalizedLowerSha256)) {
            return true;
        }
        String cfg = this.configuredTrustedSha256;
        if (cfg != null && !cfg.isBlank()) {
            for (String token : cfg.split("[,;\\s]+")) {
                if (normalizedLowerSha256.equalsIgnoreCase(token.trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    private enum JarSignatureStatus {
        UNSIGNED,
        SIGNED_TRUSTED,
        SIGNED_UNTRUSTED,
        TAMPERED
    }

    private static JarSignatureStatus verifyJarCodeSignature(Path jarPath, Set<TrustAnchor> trustAnchors) {
        try (JarFile jarFile = new JarFile(jarPath.toFile(), true)) {
            int classCount = 0;
            int signedClassCount = 0;
            Set<CodeSigner> seenSigners = new LinkedHashSet<>();
            byte[] buf = new byte[8192];
            Enumeration<JarEntry> entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (name.startsWith("META-INF/")) {
                    continue;
                }
                // 完整读取条目以触发 JarFile 内置摘要与签名验签（若被篡改会抛出 SecurityException）
                try (InputStream in = jarFile.getInputStream(entry)) {
                    while (in.read(buf) != -1) {
                        // verify digest
                    }
                }
                if (name.endsWith(".class")) {
                    classCount++;
                    CodeSigner[] signers = entry.getCodeSigners();
                    if (signers != null && signers.length > 0) {
                        signedClassCount++;
                        Collections.addAll(seenSigners, signers);
                    }
                }
            }
            if (classCount == 0 || signedClassCount != classCount || seenSigners.isEmpty()) {
                return JarSignatureStatus.UNSIGNED;
            }
            if (trustAnchors == null || trustAnchors.isEmpty()) {
                return JarSignatureStatus.SIGNED_UNTRUSTED;
            }
            CertPathValidator validator = CertPathValidator.getInstance("PKIX");
            PKIXParameters pkixParams = new PKIXParameters(trustAnchors);
            // 关闭在线 CRL/OCSP 网络回源，兼顾企业内网离线场景，同时严格校验证书链签名与有效期
            pkixParams.setRevocationEnabled(false);
            for (CodeSigner signer : seenSigners) {
                CertPath certPath = signer.getSignerCertPath();
                if (certPath == null || certPath.getCertificates().isEmpty()) {
                    return JarSignatureStatus.SIGNED_UNTRUSTED;
                }
                for (Certificate c : certPath.getCertificates()) {
                    if (!(c instanceof X509Certificate x509)) {
                        return JarSignatureStatus.SIGNED_UNTRUSTED;
                    }
                    x509.checkValidity();
                }
                try {
                    validator.validate(certPath, pkixParams);
                } catch (Exception certEx) {
                    return JarSignatureStatus.SIGNED_UNTRUSTED;
                }
            }
            return JarSignatureStatus.SIGNED_TRUSTED;
        } catch (SecurityException se) {
            return JarSignatureStatus.TAMPERED;
        } catch (Exception e) {
            return JarSignatureStatus.UNSIGNED;
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0x0F, 16));
            sb.append(Character.forDigit(b & 0x0F, 16));
        }
        return sb.toString();
    }
}
