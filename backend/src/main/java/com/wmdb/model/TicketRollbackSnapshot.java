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
 * 工单变更前 Fail-Closed 镜像回滚快照实体（V18 ticket_rollback_snapshot）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("ticket_rollback_snapshot")
public class TicketRollbackSnapshot {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long ticketId;

    private Long instanceId;

    private String dbName;

    private Integer statementCount;

    private Integer backedUpRows;

    private Integer failClosedEnforced;

    private String rollbackSql;

    private String snapshotSha256;

    private Long restoreTicketId;

    /** READY | RESTORE_TICKET_CREATED | VERIFIED | FAILED */
    private String status;

    private Date createdAt;
}
