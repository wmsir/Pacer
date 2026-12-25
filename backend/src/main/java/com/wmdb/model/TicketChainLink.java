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
 * 关联工单链路实体类（支持跨环境一键晋级 PROMOTE 与混写脚本拆分链 SPLIT_CHAIN）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("ticket_chain_link")
public class TicketChainLink {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    @JsonSerialize(using = ToStringSerializer.class)
    private Long parentTicketId;

    @JsonSerialize(using = ToStringSerializer.class)
    private Long childTicketId;

    /** PROMOTE | SPLIT_CHAIN */
    private String linkType;

    private Integer seqOrder;

    private String sourceEnv;

    private String targetEnv;

    private String createdBy;

    private Date createdAt;
}
