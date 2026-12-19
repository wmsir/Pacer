package com.wmdb.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 驱动加载或连通性探测请求 DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DriverTestRequestDTO {

    private String dbType;
    private String jdbcUrl;
    private String username;
    private String password;
}
