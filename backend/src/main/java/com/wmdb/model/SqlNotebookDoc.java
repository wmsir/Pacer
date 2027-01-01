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
 * 团队协作交互式 SQL 笔记本实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sql_notebook_doc")
public class SqlNotebookDoc {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String title;

    private String description;

    private String cellsJson;

    private Integer sharedFlag;

    private String tags;

    private Long createdBy;

    private String createdByName;

    private Date createdAt;

    private Date updatedAt;
}
