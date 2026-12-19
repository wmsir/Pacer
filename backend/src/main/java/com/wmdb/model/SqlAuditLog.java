package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

import java.util.Date;

/**
 * SQL 执行防抵赖日志实体类（B13）
 * <p>
 * 映射 sql_audit_log 表，记录执行详情、执行人、执行时间与耗时，采用串行加锁 SM3 哈希链机制防止日志篡改与分叉。
 * </p>
 */
@Data
@TableName("sql_audit_log")
public class SqlAuditLog {

    private String tenantId;

    @TableId(type = IdType.AUTO)
    @JsonSerialize(using = ToStringSerializer.class)
    private Long id;

    @JsonSerialize(using = ToStringSerializer.class)
    private Long ticketId;

    private String executeSql;

    private Long costTimeMs;

    private String status;

    private String errorTrace;

    /** 执行人账号或系统引擎标识（纳入 SM3 v2 签名） */
    private String executor;

    /** 执行时间 UTC ISO-8601 字符串（纳入 SM3 v2 签名，避免数据库时区/毫秒截断漂移） */
    private String executeTime;

    /** 哈希链签名版本：1=历史旧版，2=全字段新版(prevHash|ticketId|executor|executeTime|status|costMs|sql) */
    private Integer hashVersion;

    private String previousHash;

    private String currentHash;

    private String rollbackSql;

    private Date createdAt;
}
