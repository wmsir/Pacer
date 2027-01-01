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
 * 团队参数化共享查询模板与内网排障短链实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("team_shared_query")
public class TeamSharedQuery {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String title;

    private String description;

    private Long resourceGroupId;

    private Long instanceId;

    private String dbName;

    private String sqlTemplate;

    private String paramsSchemaJson;

    private String tags;

    private String permalinkCode;

    private Date permalinkExpiresAt;

    private Integer runCount;

    private Long createdBy;

    private String createdByName;

    private Date createdAt;

    private Date updatedAt;
}
