package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 查询台收藏的 SQL（个人可见）
 */
@Data
@TableName("saved_query")
public class SavedQuery {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    /** 所属用户（只有本人能看到和修改） */
    private Long userId;

    private String title;

    private String sqlText;

    /** 收藏时所在的实例和库，载入时用来预选；可为空 */
    private Long instanceId;

    private String dbName;

    private Date createTime;

    private Date updateTime;
}
