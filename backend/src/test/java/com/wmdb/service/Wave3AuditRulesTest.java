package com.wmdb.service;

import com.wmdb.mapper.SqlAuditRuleMapper;
import com.wmdb.model.SqlAuditRule;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Wave 3 离线单测：覆盖 F1 可配置 SQL 审核规则库（内置 36 条规则 + 自定义正则规则）。
 */
class Wave3AuditRulesTest {

    private final SqlAuditRuleEngine engine = new SqlAuditRuleEngine(new SqlAuditRuleService(mock(SqlAuditRuleMapper.class)));

    @Test
    void builtInRuleCatalogHas10CommunityAnd26ProRules() {
        List<SqlAuditRule> rules = SqlAuditRuleService.buildBuiltInRuleDefinitions("1");
        assertEquals(36, rules.size());
        long communityCount = rules.stream().filter(r -> "COMMUNITY".equals(r.getEdition())).count();
        long proCount = rules.stream().filter(r -> "PRO".equals(r.getEdition())).count();
        assertEquals(10, communityCount);
        assertEquals(26, proCount);
    }

    @Test
    void blocksDangerousDmlAndDdlStatements() {
        List<SqlAuditRule> all = SqlAuditRuleService.buildBuiltInRuleDefinitions("1");
        String sql = "UPDATE orders SET status = 0;\n"
                + "DELETE FROM orders WHERE 1 = 1;\n"
                + "DROP TABLE orders;\n"
                + "TRUNCATE TABLE logs;\n"
                + "GRANT ALL PRIVILEGES ON *.* TO 'hacker'@'%';";

        SqlAuditRuleEngine.AuditReport report = engine.evaluateWithRules(sql, "mysql", all);
        assertFalse(report.isPassed());
        assertTrue(report.getBlockCount() >= 5);
        Set<String> codes = report.getViolations().stream()
                .map(SqlAuditRuleEngine.RuleViolation::getRuleCode).collect(Collectors.toSet());
        assertTrue(codes.contains("DML_NO_WHERE"));
        assertTrue(codes.contains("DML_WHERE_ALWAYS_TRUE"));
        assertTrue(codes.contains("DDL_FORBID_DROP_TABLE"));
        assertTrue(codes.contains("DDL_FORBID_TRUNCATE"));
        assertTrue(codes.contains("SEC_FORBID_GRANT_REVOKE"));
        String msg = SqlAuditRuleEngine.formatBlockingMessage(report);
        assertTrue(msg.contains("SQL 未通过审核规则校验"));
        assertFalse(msg.contains("SQL Lint Error"));
    }

    @Test
    void checksCreateTableGovernanceAndNamingRules() {
        List<SqlAuditRule> all = SqlAuditRuleService.buildBuiltInRuleDefinitions("1");
        String badCreate = "CREATE TABLE BadTable (\n"
                + "  UserName VARCHAR(5000),\n"
                + "  price FLOAT,\n"
                + "  KEY bad_idx (UserName)\n"
                + ") ENGINE=MyISAM DEFAULT CHARSET=utf8;";

        SqlAuditRuleEngine.AuditReport report = engine.evaluateWithRules(badCreate, "mysql", all);
        assertFalse(report.isPassed()); // missing primary key is BLOCK
        Set<String> codes = report.getViolations().stream()
                .map(SqlAuditRuleEngine.RuleViolation::getRuleCode).collect(Collectors.toSet());
        assertTrue(codes.contains("DDL_REQUIRE_PRIMARY_KEY"));
        assertTrue(codes.contains("DDL_REQUIRE_TABLE_COMMENT"));
        assertTrue(codes.contains("DDL_REQUIRE_COLUMN_COMMENT"));
        assertTrue(codes.contains("DDL_TABLE_NAMING"));
        assertTrue(codes.contains("DDL_COLUMN_NAMING"));
        assertTrue(codes.contains("DDL_VARCHAR_MAX_LENGTH"));
        assertTrue(codes.contains("DDL_FORBID_FLOAT_DOUBLE"));
        assertTrue(codes.contains("DDL_INDEX_NAMING"));
        assertTrue(codes.contains("DDL_REQUIRE_UTF8MB4"));
        assertTrue(codes.contains("DDL_REQUIRE_INNODB"));
    }

    @Test
    void compliantCreateTablePassesWithZeroBlockAndZeroWarn() {
        List<SqlAuditRule> all = SqlAuditRuleService.buildBuiltInRuleDefinitions("1");
        String goodCreate = "CREATE TABLE `order_item` (\n"
                + "  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键ID',\n"
                + "  `order_no` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '订单号',\n"
                + "  `amount` DECIMAL(18, 2) NOT NULL DEFAULT 0.00 COMMENT '金额',\n"
                + "  PRIMARY KEY (`id`),\n"
                + "  UNIQUE KEY `uk_order_no` (`order_no`)\n"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='订单明细表';";

        SqlAuditRuleEngine.AuditReport report = engine.evaluateWithRules(goodCreate, "mysql", all);
        assertTrue(report.isPassed());
        assertEquals(0, report.getBlockCount());
        assertEquals(0, report.getWarnCount());
    }

    @Test
    void evaluatesCustomRegexRules() {
        List<SqlAuditRule> rules = new ArrayList<>(SqlAuditRuleService.buildBuiltInRuleDefinitions("1"));
        rules.add(SqlAuditRule.builder()
                .ruleCode("CUSTOM_FORBID_TEST_PREFIX")
                .ruleName("禁止操作 tmp_test 表")
                .category("CUSTOM")
                .edition("PRO")
                .severity("BLOCK")
                .enabled(1)
                .paramValue("tmp_test_[a-z0-9_]+")
                .fixSuggestion("请更换正式业务表名")
                .builtIn(0)
                .build());

        SqlAuditRuleEngine.AuditReport report = engine.evaluateWithRules(
                "INSERT INTO tmp_test_demo (id) VALUES (1);", "mysql", rules);
        assertFalse(report.isPassed());
        assertTrue(report.getViolations().stream()
                .anyMatch(v -> "CUSTOM_FORBID_TEST_PREFIX".equals(v.getRuleCode())));
    }
}
