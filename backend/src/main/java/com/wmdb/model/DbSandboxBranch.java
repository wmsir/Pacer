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
 * 开发特性数据库分支沙箱实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("db_sandbox_branch")
public class DbSandboxBranch {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String branchName;

    private Long parentInstanceId;

    private String parentDbName;

    private String branchSchemaName;

    private String seedMode;

    private Integer sampleRowsLimit;

    private Integer ttlHours;

    private Date expiresAt;

    private Long mergedTicketId;

    private String status;

    private Long createdBy;

    private Date createdAt;
}
