package com.wmdb.security;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * OpenAPI 外部接入客户端配置（通过 wmdb.openapi.clients.* 配置 AK -> SK/租户/主体）
 */
@Data
@Component
@ConfigurationProperties(prefix = "wmdb.openapi")
public class OpenApiProperties {

    /**
     * accessKey -> ClientConfig 映射，默认空集合（未显式配置则一律拒绝）
     */
    private Map<String, ClientConfig> clients = new HashMap<>();

    @Data
    public static class ClientConfig {
        private String secretKey;
        private String tenantId = "1";
        private String principal;
        private String scopes = "instances:read,tickets:read,tickets:write";
        private String ipWhitelist;
        private boolean enabled = true;
    }
}
