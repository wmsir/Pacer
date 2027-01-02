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
 * 事务自动回滚沙盒 SQL 单元测试用例实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sql_unit_test_case")
public class SqlUnitTestCase {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String suiteName;

    private String caseName;

    private Long instanceId;

    private String dbName;

    private String setupSql;

    private String actSql;

    private String assertionMode;

    private String expectedJson;

    private String lastStatus;

    private Long lastDurationMs;

    private String lastMessage;

    private Date lastRunAt;

    private Date createdAt;
}
