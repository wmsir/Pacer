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
 * Policy-as-Code 自定义 SQL 审核规则 DSL 实体（V18 custom_policy_dsl_rule）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("custom_policy_dsl_rule")
public class CustomPolicyDslRule {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String ruleCode;

    private String title;

    /** DDL | DML | DQL | SECURITY | PERFORMANCE */
    private String category;

    /** BLOCK | WARN | INFO */
    private String severity;

    /** ALL | PROD | TEST | DEV */
    private String envScope;

    /**
     * TABLE_REQUIRED_COLUMNS | MAX_INDEX_COUNT | MAX_VARCHAR_LEN | MAX_IN_ITEMS
     * | NAMING_REGEX | FORBIDDEN_AST_CLAUSE | REQUIRE_COMMENT
     */
    private String dslKind;

    private String dslConfigJson;

    private String positiveSamplesJson;

    private String negativeSamplesJson;

    private Integer enabled;

    private Integer lastTestPassed;

    private String createdBy;

    private Date createdAt;

    private Date updatedAt;
}
