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
 * 桌面客户端企业终端管控 (MDM) 策略实体（P4）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("desktop_mdm_policy")
public class DesktopMdmPolicy {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Boolean allowDirectConnections;

    private Boolean allowLocalUnwatermarkedExport;

    private Boolean allowDbeaverImport;

    private Boolean allowConnectionExport;

    private Boolean allowLocalMcpManaged;

    private Boolean enforceManagedGateway;

    private Integer vaultLockTimeoutSec;

    private Boolean syncDesktopAuditToServer;

    private String updatedBy;

    private Date updatedAt;
}
