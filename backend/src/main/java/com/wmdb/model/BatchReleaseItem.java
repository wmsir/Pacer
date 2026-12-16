package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("batch_release_item")
public class BatchReleaseItem {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String tenantId;
    private Long jobId;
    private Integer stageOrder;
    private String env;
    private Long instanceId;
    private String instanceName;
    private String dbName;
    private Long ticketId;
    private String status;
    private String message;
    private Date updatedAt;
}
