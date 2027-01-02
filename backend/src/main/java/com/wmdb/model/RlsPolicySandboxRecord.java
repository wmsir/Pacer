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
 * PostgreSQL 行级安全（RLS）策略设计与多租户沙盒模拟记录实体（V18 rls_policy_sandbox_record）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("rls_policy_sandbox_record")
public class RlsPolicySandboxRecord {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long instanceId;

    private String dbName;

    private String schemaName;

    private String tableName;

    private String policyName;

    private String commandScope;

    private String targetRoles;

    private String usingExpr;

    private String withCheckExpr;

    private String generatedDdl;

    private String lastSimSummaryJson;

    private String createdBy;

    private Date createdAt;
}
