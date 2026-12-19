package com.wmdb.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 驱动探测与连通性测试响应 DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DriverTestResultDTO {

    private boolean success;
    private String dbType;
    private String driverClassName;
    private String driverVersion;
    private String source;
    private String databaseProductName;
    private String databaseProductVersion;
    private long latencyMs;
    private String message;
}
