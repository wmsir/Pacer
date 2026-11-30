package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.PostConstruct;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * 存储服务
 * <p>
 * 负责处理 SQL 脚本文件的存储。实现长短文分流机制：
 * 小文件直接转文本，超大文件上传至 MinIO 并截取摘要防 OOM。
 * </p>
 *
 * @author wm
 * @date 2023-10-25
 */
@Service
public class StorageService {

    /**
     * MinIO 客户端
     */
    private MinioClient minioClient;

    @Value("${wmdb.minio.endpoint}")
    private String endpoint;

    @Value("${wmdb.minio.access-key}")
    private String accessKey;

    @Value("${wmdb.minio.secret-key}")
    private String secretKey;

    @Value("${wmdb.minio.bucket}")
    private String bucketName;

    /**
     * 初始化 MinIO 客户端
     */
    @PostConstruct
    public void init() {
        this.minioClient = MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .build();
    }

    /**
     * 获取 MinIO 客户端实例
     * @return MinioClient
     */
    public MinioClient getMinioClient() {
        return minioClient;
    }

    /**
     * 获取 Bucket Name
     * @return 存储桶名称
     */
    public String getBucketName() {
        return bucketName;
    }

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            ".sql", ".txt", ".json", ".csv", ".zip", ".bpmn", ".xml"
    );

    /**
     * S9: 严格净化上传文件名：仅保留安全 basename，清除路径分隔符与 ..，并强制校验白名单扩展名
     */
    public static String sanitizeFilename(String originalFilename) {
        if (originalFilename == null || originalFilename.trim().isEmpty()) {
            return "upload.sql";
        }
        String name = originalFilename.trim();
        // 剥离 Windows/Unix 路径前缀，仅保留 basename
        int lastSlash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (lastSlash >= 0) {
            name = name.substring(lastSlash + 1);
        }
        // 移除控制字符与空字节
        name = name.replaceAll("[\\x00-\\x1F\\x7F]", "");
        if (name.isEmpty() || name.contains("..")) {
            throw new BusinessException("A0400", "非法文件名：不允许包含路径穿越字符");
        }

        int dotIdx = name.lastIndexOf('.');
        if (dotIdx <= 0 || dotIdx == name.length() - 1) {
            throw new BusinessException("A0400", "上传文件缺少有效扩展名，仅支持 .sql/.txt/.json/.csv/.zip/.bpmn/.xml");
        }
        String ext = name.substring(dotIdx).toLowerCase(Locale.ROOT);
        if (!ALLOWED_EXTENSIONS.contains(ext)) {
            throw new BusinessException("A0400", "不支持的文件扩展名 [" + ext + "]，仅允许 .sql/.txt/.json/.csv/.zip/.bpmn/.xml");
        }

        String stem = name.substring(0, dotIdx).replaceAll("[^A-Za-z0-9._-]", "_");
        while (stem.contains("..")) {
            stem = stem.replace("..", "_");
        }
        if (stem.isEmpty()) {
            stem = "file";
        }
        if (stem.length() > 80) {
            stem = stem.substring(0, 80);
        }
        return stem + ext;
    }

    /**
     * 处理上传的 SQL 文件
     *
     * @param file 上传的文件对象
     * @return 存储结果封装（含 SQL 文本或 OSS Key）
     * @throws Exception 上传或读取异常
     */
    public StorageResult processSqlFile(MultipartFile file) throws Exception {
        String safeFilename = sanitizeFilename(file.getOriginalFilename());
        long size = file.getSize();
        StorageResult result = new StorageResult();

        if (size <= 1024 * 1024) { // <= 1MB
            String content = new String(file.getBytes(), StandardCharsets.UTF_8);
            result.setSqlText(content);
            result.setAstCheckText(content);
            result.setAttachmentOssKey(null);
        } else { // > 1MB
            // Upload to MinIO with strictly sanitized object key
            String objectKey = UUID.randomUUID().toString() + "-" + safeFilename;
            minioClient.putObject(
                    PutObjectArgs.builder()
                            .bucket(bucketName)
                            .object(objectKey)
                            .stream(file.getInputStream(), size, -1)
                            .contentType("application/octet-stream")
                            .build()
            );

            // Extract 50 lines for summary, 100 lines for AST parse
            StringBuilder summary = new StringBuilder();
            StringBuilder astText = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int count = 0;
                while ((line = reader.readLine()) != null && count < 100) {
                    if (count < 50) {
                        summary.append(line).append("\n");
                    }
                    astText.append(line).append("\n");
                    count++;
                }
            }
            summary.append("...[内容过长已截断]");

            result.setSqlText(summary.toString());
            result.setAstCheckText(astText.toString());
            result.setAttachmentOssKey(objectKey);
        }

        return result;
    }

    /**
     * 存储结果内部类
     */
    public static class StorageResult {
        /**
         * SQL 文本（全量或摘要）
         */
        private String sqlText;

        /**
         * 专用于 AST 预检的 100 行有效 SQL（无后缀）
         */
        private String astCheckText;

        /**
         * 附件在 MinIO 中的 Key
         */
        private String attachmentOssKey;

        public String getSqlText() {
            return sqlText;
        }

        public void setSqlText(String sqlText) {
            this.sqlText = sqlText;
        }

        public String getAstCheckText() {
            return astCheckText;
        }

        public void setAstCheckText(String astCheckText) {
            this.astCheckText = astCheckText;
        }

        public String getAttachmentOssKey() {
            return attachmentOssKey;
        }

        public void setAttachmentOssKey(String attachmentOssKey) {
            this.attachmentOssKey = attachmentOssKey;
        }
    }
}
