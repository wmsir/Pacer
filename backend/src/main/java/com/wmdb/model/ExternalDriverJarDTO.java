package com.wmdb.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 外置驱动目录中的 JAR 包元数据 DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ExternalDriverJarDTO {

    private String fileName;
    private long sizeBytes;
    private String sha256;
    private Boolean trustedHash;
    private Boolean jarSigned;
    private String uploadedAt;
    private List<String> boundDbTypes;
    private List<DetectedDriverDTO> detectedDrivers;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class DetectedDriverDTO {
        private String className;
        private String version;
    }
}
