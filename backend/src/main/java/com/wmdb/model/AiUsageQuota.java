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
 * AI 助手按人每日调用配额统计实体（F9）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("ai_usage_quota")
public class AiUsageQuota {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String username;

    /** YYYY-MM-DD */
    private String usageDate;

    private Integer callCount;

    private Date updatedAt;
}
