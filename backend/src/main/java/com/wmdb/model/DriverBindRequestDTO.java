package com.wmdb.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 绑定或恢复内置驱动请求 DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DriverBindRequestDTO {

    private String dbType;
    private String jarFileName;
    private String driverClassName;
}
