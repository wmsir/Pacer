package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("schema_drift_record")
public class SchemaDriftRecord {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String tenantId;
    private Long baselineId;
    private Long instanceId;
    private String instanceName;
    private String dbName;
    private Boolean hasDrift;
    private Integer addedTables;
    private Integer removedTables;
    private Integer modifiedTables;
    private String diffSummary;
    private String diffDdl;
    private String checkedBy;
    private Date checkedAt;
}
