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
 * 多人实时协作排障查询房间实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("live_collab_query_room")
public class LiveCollabQueryRoom {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String roomCode;

    private String title;

    private String hostUsername;

    private Long instanceId;

    private String dbName;

    private String sharedSql;

    private String cursorMapJson;

    private String lastResultSnapshotJson;

    private String annotationsJson;

    private String status;

    private Date expiresAt;

    private Date createdAt;

    private Date updatedAt;
}
