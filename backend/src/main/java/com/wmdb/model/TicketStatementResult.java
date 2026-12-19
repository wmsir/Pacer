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
 * 工单逐条语句执行进度与结果明细实体（S2 / F8 / B19）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("ticket_statement_result")
public class TicketStatementResult {

    @TableId(type = IdType.AUTO)
    @JsonSerialize(using = ToStringSerializer.class)
    private Long id;

    private String tenantId;

    @JsonSerialize(using = ToStringSerializer.class)
    private Long ticketId;

    /** 语句序号（从 1 开始） */
    private Integer stmtIndex;

    private String sqlText;

    /** 执行模式说明（例如 PK_CHUNKED_BATCH / SINGLE_STATEMENT / SKIPPED） */
    private String execMode;

    /** PENDING / RUNNING / SUCCESS / FAILED / SKIPPED / CANCELLED */
    private String status;

    private Long affectedRows;

    private Long costTimeMs;

    private String errorMessage;

    private Date executedAt;
}
