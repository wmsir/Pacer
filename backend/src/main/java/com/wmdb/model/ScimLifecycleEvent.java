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
 * SCIM 2.0 人员生命周期联动处置事件流水实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("scim_lifecycle_event")
public class ScimLifecycleEvent {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    /** JOINER | MOVER | LEAVER | REACTIVATE | UPDATE */
    private String eventType;

    private String externalId;

    private String username;

    private String previousDepartment;

    private String newDepartment;

    private String previousResourceGroup;

    private String newResourceGroup;

    private String actionsTaken;

    private String actor;

    /** SUCCESS | PARTIAL | FAILED */
    private String status;

    private Date createdAt;
}
