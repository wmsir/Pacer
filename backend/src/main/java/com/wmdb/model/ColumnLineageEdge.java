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
 * 字段级数据血缘关系边实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("column_lineage_edge")
public class ColumnLineageEdge {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long sourceInstanceId;

    private String sourceDb;

    private String sourceTable;

    private String sourceColumn;

    private String targetType;

    private String targetRefId;

    private String targetName;

    private String targetColumn;

    private String transformExpr;

    private String inheritedMaskLevel;

    private Date updatedAt;
}
