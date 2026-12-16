package com.wmdb.license;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 本次安装的唯一标识（形如 PCR-1A2B-3C4D-5E6F-7A8B），首次启动时生成并保存在数据目录。
 * <p>
 * 客户把它发给厂商即可签发绑定本安装的授权码。容器部署时请把数据目录挂成持久卷，否则重建容器会换一个标识。
 * </p>
 */
@Slf4j
public final class InstallationIdentity {

    static final String FILE_NAME = "installation.id";
    /** 历史上误提交到代码仓库的共享安装标识，检测到时必须重新生成以防授权绑定冲突 */
    static final Set<String> COMPROMISED_IDS = Set.of("PCR-F166-A6F6-D4D3-482C");
    private static final Pattern VALID = Pattern.compile("^PCR(-[0-9A-F]{4}){4}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private InstallationIdentity() {
    }

    public static String loadOrCreate(Path dataDir) {
        Path file = dataDir.resolve(FILE_NAME);
        try {
            if (Files.isRegularFile(file)) {
                String existing = Files.readString(file, StandardCharsets.UTF_8).trim().toUpperCase(Locale.ROOT);
                if (COMPROMISED_IDS.contains(existing)) {
                    log.warn("检测到历史上误提交至代码仓库的共享安装标识 {}（{}），将强制重新生成唯一安装标识", existing, file);
                } else if (VALID.matcher(existing).matches()) {
                    return existing;
                } else {
                    log.warn("安装标识文件 {} 内容无效，将重新生成", file);
                }
            }
            String fresh = generate();
            while (COMPROMISED_IDS.contains(fresh)) {
                fresh = generate();
            }
            Files.createDirectories(dataDir);
            Files.writeString(file, fresh + System.lineSeparator(), StandardCharsets.UTF_8);
            log.info("已生成新的安装标识 {}，保存在 {}", fresh, file.toAbsolutePath());
            return fresh;
        } catch (IOException e) {
            String transientId = generate();
            log.warn("无法读写安装标识文件 {}（{}），本次运行使用临时标识 {}；绑定安装的授权将无法使用，请检查数据目录权限",
                    file.toAbsolutePath(), e.getMessage(), transientId);
            return transientId;
        }
    }

    static String generate() {
        byte[] bytes = new byte[8];
        RANDOM.nextBytes(bytes);
        String hex = HexFormat.of().withUpperCase().formatHex(bytes);
        return "PCR-" + hex.substring(0, 4) + "-" + hex.substring(4, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16);
    }

    public static boolean isValid(String id) {
        return id != null && VALID.matcher(id.trim()).matches();
    }
}
