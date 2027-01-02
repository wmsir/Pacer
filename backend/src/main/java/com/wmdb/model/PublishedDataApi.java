package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 低代码受控脱敏数据服务 API 实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("published_data_api")
public class PublishedDataApi {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String apiCode;

    private String title;

    private String description;

    private String pathSlug;

    private Long instanceId;

    private String dbName;

    private String parameterizedSql;

    private String paramsSchemaJson;

    private String scopeTokenHash;

    private String tokenPrefix;

    private Integer qpsLimit;

    private Integer cacheTtlSec;

    private String ipAllowlist;

    private Integer enabled;

    private Long callCount;

    private Long createdBy;

    private Date createdAt;

    private Date updatedAt;
}
