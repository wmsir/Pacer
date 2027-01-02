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
 * SQL 数据质量断言与变更后不变量规则实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sql_quality_assertion")
public class SqlQualityAssertion {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String suiteName;

    private Long instanceId;

    private String dbName;

    private String targetTable;

    private String assertionType;

    private String assertionSql;

    private String expectedValue;

    private String severity;

    private Integer bindToTicketExecution;

    private Integer enabled;

    private String lastStatus;

    private String lastDetail;

    private Date lastRunAt;

    private Long createdBy;

    private Date createdAt;
}
