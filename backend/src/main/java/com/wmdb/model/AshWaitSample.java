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
 * ASH 活跃会话等待采样记录实体（V17 ash_wait_sample）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("ash_wait_sample")
public class AshWaitSample {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long instanceId;

    private String dbName;

    private Date sampledAt;

    private String waitCategory;

    private String waitEvent;

    private Integer activeSessions;

    private String blockingSessionId;

    private String sqlFingerprint;

    private String sampleSql;
}
