package com.wmdb.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.sandbox.JdbcSandboxWorkerMain;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 外部 JDBC 驱动进程级隔离沙箱执行器（P4）
 * <p>
 * 1. 严格清洗子进程环境变量，彻底剥离主密钥、JWT、加密私钥、存储与回调凭据，防止外置驱动窃取宿主敏感配置；
 * 2. 通过受限堆内存（-Xms32m -Xmx256m）、独立临时工作目录与严格超时强制销毁机制运行独立 Worker JVM；
 * 3. 通过 STDIN/STDOUT 单行 JSON 协议执行驱动连接测试或只读查询，用后自动回收临时目录。
 * </p>
 */
@Slf4j
@Service
public class JdbcDriverSandboxExecutor {

    private static final int MAX_STDOUT_BYTES = 4 * 1024 * 1024;
    private static final int MAX_STDERR_BYTES = 64 * 1024;
    private static final Pattern SAFE_CLASS_NAME =
            Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+$");

    private static final Set<String> EXPLICIT_STRIPPED_EXACT = Set.of(
            "WMDB_DB_AES_KEY",
            "WMDB_JWT_SECRET",
            "WMDB_RSA_PRIVATE_KEY",
            "WMDB_SM2_PRIVATE_KEY",
            "DATABASE_URL",
            "DB_PASSWORD",
            "GOOGLE_APPLICATION_CREDENTIALS"
    );

    private static final List<String> STRIPPED_PREFIXES = List.of(
            "MINIO_",
            "REDIS_",
            "WMDB_SCIM_",
            "WMDB_IM_",
            "WMDB_AI_",
            "WMDB_MAIL_",
            "WMDB_SMS_",
            "WMDB_KMS_",
            "WMDB_LICENSE_",
            "WMDB_OPENAPI_",
            "WMDB_AUTH_",
            "WMDB_SSO_",
            "WMDB_OIDC_",
            "WMDB_LDAP_",
            "WMDB_ADMIN_",
            "SPRING_DATASOURCE_",
            "SPRING_DATA_",
            "SPRING_MAIL_",
            "MYSQL_",
            "POSTGRES_",
            "AWS_",
            "ALIYUN_",
            "TENCENT_",
            "AZURE_",
            "GCP_",
            "DOCKER_",
            "KUBERNETES_"
    );

    private static final List<String> STRIPPED_SUFFIXES = List.of(
            "_PASSWORD",
            "_PASSWD",
            "_PWD",
            "_SECRET",
            "_TOKEN",
            "_KEY",
            "_CREDENTIAL",
            "_CREDENTIALS",
            "_AUTH",
            "_CERT",
            "_PASSPHRASE"
    );

    private static final List<String> STRIPPED_SUBSTRINGS = List.of(
            "SECRET",
            "PASSWORD",
            "PASSWD",
            "TOKEN",
            "PRIVATE_KEY",
            "API_KEY",
            "ACCESS_KEY",
            "AES_KEY",
            "MASTER_KEY",
            "SIGNING_KEY",
            "CREDENTIAL"
    );

    @Value("${wmdb.drivers.sandbox-worker-enabled:false}")
    private boolean sandboxWorkerEnabled = false;

    @Value("${wmdb.drivers.sandbox-max-heap-mb:256}")
    private int maxHeapMb = 256;

    private final ObjectMapper objectMapper;

    @Autowired
    public JdbcDriverSandboxExecutor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public boolean isSandboxWorkerEnabled() {
        return sandboxWorkerEnabled;
    }

    public void setSandboxWorkerEnabled(boolean sandboxWorkerEnabled) {
        this.sandboxWorkerEnabled = sandboxWorkerEnabled;
    }

    public void setMaxHeapMb(int maxHeapMb) {
        this.maxHeapMb = maxHeapMb;
    }

    /**
     * 静态纯方法：构建经过严格脱敏清洗的子进程环境变量映射，确保沙箱 Worker 无法读取任何宿主密钥与敏感凭据。
     */
    public static Map<String, String> buildSanitizedEnvironment(Map<String, String> baseEnv) {
        if (baseEnv == null || baseEnv.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, String> clean = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : baseEnv.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) {
                continue;
            }
            if (isSensitiveEnvKey(key)) {
                continue;
            }
            if (entry.getValue() != null) {
                clean.put(key, entry.getValue());
            }
        }
        return clean;
    }

    public static boolean isSensitiveEnvKey(String envKey) {
        if (envKey == null || envKey.isBlank()) {
            return true;
        }
        String upper = envKey.trim().toUpperCase(Locale.ROOT);
        if (EXPLICIT_STRIPPED_EXACT.contains(upper)) {
            return true;
        }
        for (String prefix : STRIPPED_PREFIXES) {
            if (upper.startsWith(prefix)) {
                return true;
            }
        }
        for (String suffix : STRIPPED_SUFFIXES) {
            if (upper.endsWith(suffix)) {
                return true;
            }
        }
        for (String sub : STRIPPED_SUBSTRINGS) {
            if (upper.contains(sub)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 在进程级隔离沙箱子进程中加载外置驱动 JAR 并执行只读探测或查询。
     */
    public Map<String, Object> executeInSandbox(Path driverJar, String driverClass, String jdbcUrl,
                                                String username, String password, String sql,
                                                int maxRows, int timeoutSec) {
        if (driverJar == null || !Files.isRegularFile(driverJar)) {
            throw new BusinessException("A0400", "驱动 JAR 文件不存在或不可读取");
        }
        if (driverClass == null || !SAFE_CLASS_NAME.matcher(driverClass.trim()).matches()) {
            throw new BusinessException("A0400", "非法的数据库驱动类名");
        }
        if (jdbcUrl == null || jdbcUrl.isBlank() || !jdbcUrl.trim().regionMatches(true, 0, "jdbc:", 0, 5)
                || jdbcUrl.indexOf('\r') >= 0 || jdbcUrl.indexOf('\n') >= 0) {
            throw new BusinessException("A0400", "非法的数据库连接地址");
        }

        int safeMaxRows = Math.max(1, Math.min(maxRows > 0 ? maxRows : 100, 5000));
        int safeTimeoutSec = Math.max(3, Math.min(timeoutSec > 0 ? timeoutSec : 15, 120));
        int safeHeapMb = Math.max(64, Math.min(maxHeapMb, 1024));

        Path sandboxTempDir = null;
        Process process = null;
        long startMs = System.currentTimeMillis();
        try {
            sandboxTempDir = Files.createTempDirectory("pacer-drv-sandbox-");
            String javaBin = resolveJavaBinary();
            String workerCp = buildWorkerClasspath(driverJar);

            List<String> cmd = new ArrayList<>();
            cmd.add(javaBin);
            cmd.add("-Xms32m");
            cmd.add("-Xmx" + safeHeapMb + "m");
            cmd.add("-Djava.io.tmpdir=" + sandboxTempDir.toAbsolutePath());
            cmd.add("-Djava.awt.headless=true");
            cmd.add("-Djdk.serialFilter=!*");
            cmd.add("-cp");
            cmd.add(workerCp);
            cmd.add(JdbcSandboxWorkerMain.class.getName());

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(sandboxTempDir.toFile());
            pb.redirectErrorStream(false);

            Map<String, String> env = pb.environment();
            env.clear();
            env.putAll(buildSanitizedEnvironment(System.getenv()));
            String tmpStr = sandboxTempDir.toAbsolutePath().toString();
            env.put("TMP", tmpStr);
            env.put("TEMP", tmpStr);
            env.put("TMPDIR", tmpStr);

            process = pb.start();

            Map<String, Object> reqPayload = new LinkedHashMap<>();
            reqPayload.put("driverClass", driverClass.trim());
            reqPayload.put("jdbcUrl", jdbcUrl.trim());
            reqPayload.put("username", username != null ? username : "");
            reqPayload.put("password", password != null ? password : "");
            reqPayload.put("sql", sql != null ? sql : "");
            reqPayload.put("maxRows", safeMaxRows);
            reqPayload.put("timeoutSec", safeTimeoutSec);
            reqPayload.put("readOnly", true);

            String jsonLine = objectMapper.writeValueAsString(reqPayload) + "\n";

            final Process activeProc = process;
            ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();

            Thread stdoutReader = new Thread(() -> drainBounded(activeProc.getInputStream(), stdoutBuf, MAX_STDOUT_BYTES), "sandbox-stdout");
            Thread stderrReader = new Thread(() -> drainBounded(activeProc.getErrorStream(), stderrBuf, MAX_STDERR_BYTES), "sandbox-stderr");
            stdoutReader.setDaemon(true);
            stderrReader.setDaemon(true);
            stdoutReader.start();
            stderrReader.start();

            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write(jsonLine.getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }

            boolean finished = process.waitFor(safeTimeoutSec + 5L, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(3L, TimeUnit.SECONDS);
                return errorMap(startMs, "隔离驱动沙箱执行超时并已强制终止进程");
            }

            stdoutReader.join(2000L);
            stderrReader.join(2000L);

            String rawStdout = stdoutBuf.toString(StandardCharsets.UTF_8).trim();
            if (rawStdout.isEmpty()) {
                String errSummary = stderrBuf.toString(StandardCharsets.UTF_8).trim();
                log.warn("[DriverSandbox] Empty stdout from sandbox worker (exit={}): {}",
                        process.exitValue(), errSummary.length() > 300 ? errSummary.substring(0, 300) : errSummary);
                return errorMap(startMs, "隔离驱动沙箱未返回有效结果（退出码 " + process.exitValue() + "）");
            }

            // 仅取最后一行完整 JSON 响应
            String lastLine = rawStdout;
            int lastNl = rawStdout.lastIndexOf('\n');
            if (lastNl >= 0) {
                lastLine = rawStdout.substring(lastNl + 1).trim();
            }
            return objectMapper.readValue(lastLine, new TypeReference<Map<String, Object>>() {
            });
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("[DriverSandbox] Sandbox execution failed: {}", e.getMessage());
            return errorMap(startMs, "隔离驱动沙箱调用失败，请检查驱动包完整性与目标库连通性");
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            deleteRecursivelyQuietly(sandboxTempDir);
        }
    }

    /**
     * 返回当前进程级驱动隔离沙箱状态与环境变量清洗统计。
     */
    public Map<String, Object> getSandboxStatus() {
        Map<String, String> hostEnv = System.getenv();
        Map<String, String> sanitized = buildSanitizedEnvironment(hostEnv);
        int strippedCount = Math.max(0, hostEnv.size() - sanitized.size());

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("sandboxWorkerEnabled", sandboxWorkerEnabled);
        status.put("javaBin", resolveJavaBinary());
        status.put("isolatedEnvKeysStripped", strippedCount);
        status.put("maxHeapMb", Math.max(64, Math.min(maxHeapMb, 1024)));
        return status;
    }

    private static String resolveJavaBinary() {
        String javaHome = System.getProperty("java.home", "");
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String exe = isWin ? "java.exe" : "java";
        if (!javaHome.isBlank()) {
            Path candidate = Path.of(javaHome, "bin", exe);
            if (Files.exists(candidate)) {
                return candidate.toAbsolutePath().toString();
            }
        }
        return exe;
    }

    private static String buildWorkerClasspath(Path driverJar) throws Exception {
        List<String> entries = new ArrayList<>();
        CodeSource cs = JdbcSandboxWorkerMain.class.getProtectionDomain().getCodeSource();
        if (cs != null && cs.getLocation() != null) {
            URL loc = cs.getLocation();
            entries.add(Path.of(loc.toURI()).toAbsolutePath().normalize().toString());
        } else {
            String cp = System.getProperty("java.class.path", "");
            if (!cp.isBlank()) {
                entries.add(cp);
            }
        }
        entries.add(driverJar.toAbsolutePath().normalize().toString());
        return String.join(File.pathSeparator, entries);
    }

    private static void drainBounded(InputStream in, ByteArrayOutputStream out, int limitBytes) {
        if (in == null) return;
        try (InputStream stream = in) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) != -1) {
                if (total < limitBytes) {
                    int writable = Math.min(n, limitBytes - total);
                    out.write(buf, 0, writable);
                    total += writable;
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void deleteRecursivelyQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    private static Map<String, Object> errorMap(long startMs, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("columns", Collections.emptyList());
        m.put("rows", Collections.emptyList());
        m.put("rowCount", 0);
        m.put("durationMs", Math.max(0L, System.currentTimeMillis() - startMs));
        m.put("error", message);
        return m;
    }
}
