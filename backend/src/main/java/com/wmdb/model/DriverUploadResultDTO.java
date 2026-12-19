package com.wmdb.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 驱动上传热加载响应 DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DriverUploadResultDTO {

    private DriverOverviewDTO overview;
    private ExternalDriverJarDTO uploadedJar;
    private int evictedPools;
}
