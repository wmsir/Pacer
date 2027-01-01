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
 * 零 SQL 参数化运营操作卡片实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("ops_action_card")
public class OpsActionCard {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String cardCode;

    private String title;

    private String category;

    private String description;

    private Long instanceId;

    private String dbName;

    private String actionKind;

    private String parameterizedSql;

    private String formFieldsJson;

    private String allowedRoles;

    private Integer requireApproval;

    private Integer runCount;

    private Integer enabled;

    private Long createdBy;

    private Date createdAt;

    private Date updatedAt;
}
