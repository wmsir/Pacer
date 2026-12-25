package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * SIEM 实时审计外发投递明细与失败追踪日志实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("siem_delivery_log")
public class SiemDeliveryLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    @JsonSerialize(using = ToStringSerializer.class)
    private Long auditLogId;

    /** SYSLOG | WEBHOOK | WORM */
    private String targetType;

    /** SUCCESS | FAILED */
    private String status;

    private Long latencyMs;

    private String errorMessage;

    private String payloadPreview;

    private Date createdAt;
}
