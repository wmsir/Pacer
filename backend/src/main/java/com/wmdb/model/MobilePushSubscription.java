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
 * 移动端锁屏离线推送通道订阅实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("mobile_push_subscription")
public class MobilePushSubscription {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String username;

    private String deviceId;

    private String platform;

    private String pushChannel;

    private String endpointUrl;

    private String authSecretEnc;

    private String eventTypes;

    private Integer enabled;

    private Date lastPushedAt;

    private Date createdAt;

    private Date updatedAt;
}
