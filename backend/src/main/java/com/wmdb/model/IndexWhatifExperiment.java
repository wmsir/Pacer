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
 * 假想索引与不可见索引金丝雀压测实验记录实体（V17 index_whatif_experiment）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("index_whatif_experiment")
public class IndexWhatifExperiment {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long instanceId;

    private String dbName;

    private String tableName;

    private String experimentMode;

    private String indexName;

    private String indexDdl;

    private String targetSql;

    private Double costBefore;

    private Double costAfter;

    private Double improvementPct;

    private String status;

    private String detailJson;

    private String createdBy;

    private Date createdAt;
}
