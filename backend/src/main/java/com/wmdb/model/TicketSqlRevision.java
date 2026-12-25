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
 * 工单 SQL 脚本版本快照实体类（支持逐行 Diff 对比与版本追溯）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("ticket_sql_revision")
public class TicketSqlRevision {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    @JsonSerialize(using = ToStringSerializer.class)
    private Long ticketId;

    private Integer revisionNo;

    private String sqlText;

    private String rollbackSqlText;

    private String sqlSha256;

    private String summary;

    private String authorUsername;

    private String authorName;

    private Date createdAt;
}
