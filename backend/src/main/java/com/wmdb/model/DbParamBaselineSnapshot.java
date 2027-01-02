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
 * 数据库内核参数基线快照实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("db_param_baseline_snapshot")
public class DbParamBaselineSnapshot {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long instanceId;

    private String dbType;

    private String snapshotLabel;

    private String variablesJson;

    private String baselineViolationsJson;

    private String capturedBy;

    private Date createdAt;
}
