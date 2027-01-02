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
 * 企业级出站治理事件 Webhook 订阅与死信记录实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("data_change_webhook")
public class DataChangeWebhook {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String webhookCode;

    private String title;

    private String eventTopics;

    private String targetUrl;

    private String hmacSecretEnc;

    private String customHeadersJson;

    private Integer retryMax;

    private Integer enabled;

    private Long successCount;

    private Long failureCount;

    private Integer lastStatusCode;

    private String lastDeadLetterJson;

    private Date lastTriggeredAt;

    private Date createdAt;

    private Date updatedAt;
}
