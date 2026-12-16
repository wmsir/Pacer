package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("schema_baseline")
public class SchemaBaseline {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String tenantId;
    private Long instanceId;
    private String instanceName;
    private String dbName;
    private String snapshotJson;
    private Integer tableCount;
    private String capturedBy;
    private Date capturedAt;
}
