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
 * 在线无锁 DDL 运行时限流、暂停恢复与人工切表控制状态实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("online_ddl_control_state")
public class OnlineDdlControlState {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long ticketId;

    private Long instanceId;

    private String dbName;

    private String tableName;

    /** PREPARING | COPYING | PAUSED | WAITING_CUTOVER | CUTOVER_APPROVED | COMPLETED | ABORTED */
    private String phase;

    /** 分块拷贝行数（100..20000） */
    private Integer chunkSize;

    /** 最大主从复制延迟容忍秒数（1..120） */
    private Integer maxLagSec;

    /** 是否开启人工确认原子切表闸门（1=开启，0=自动切表） */
    private Integer requireManualCutover;

    /** 放行原子切表的审批操作人 */
    private String cutoverApprovedBy;

    /** 磁盘 2.2x 安全余量预检结果（1=通过，0=未通过） */
    private Integer diskCheckPassed;

    /** 执行进度百分比（0..100） */
    private Integer progressPct;

    /** 扩展状态与审计事件明细（JSON 文本） */
    private String detailJson;

    private Date updatedAt;
}
