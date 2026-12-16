package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.license.Edition;
import com.wmdb.license.LicenseService;
import com.wmdb.mapper.SqlAuditRuleMapper;
import com.wmdb.model.SqlAuditRule;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 可配置 SQL 审核规则库管理服务（F1）
 * <p>
 * 内置 36 条覆盖 DML 安全、DDL 规范、命名约束、性能反模式与高危权限的审核规则：
 * - 社区版自带 10 条核心安全规则（全量生效并支持开关与严重级别调整）；
 * - 专业版 / 企业版解锁全部 36 条规则及自定义正则规则创建。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SqlAuditRuleService {

    private static final Set<String> VALID_SEVERITIES = Set.of("BLOCK", "WARN", "INFO");
    private static final Set<String> VALID_ENV_SCOPES = Set.of("ALL", "PROD", "NON_PROD");
    private static final Set<String> VALID_CATEGORIES = Set.of("DML", "DDL", "NAMING", "PERFORMANCE", "SECURITY", "CUSTOM");

    private final SqlAuditRuleMapper ruleMapper;

    @Autowired(required = false)
    private LicenseService licenseService;

    @Value("${wmdb.audit-rules.unlock-all:false}")
    private boolean unlockAllForDev;

    public boolean isProRulesUnlocked() {
        if (unlockAllForDev || licenseService == null) {
            return true;
        }
        Edition ed = licenseService.currentEdition();
        return ed == Edition.PROFESSIONAL || ed == Edition.ENTERPRISE;
    }

    /**
     * 幂等初始化当前租户的全部 36 条内置审核规则。
     */
    public synchronized List<SqlAuditRule> ensureDefaultRulesSeeded() {
        String tenantId = resolveTenant();
        List<SqlAuditRule> existing = ruleMapper.selectList(new QueryWrapper<SqlAuditRule>().orderByAsc("id"));
        Set<String> existingCodes = new HashSet<>();
        if (existing != null) {
            for (SqlAuditRule r : existing) {
                if (r.getRuleCode() != null) {
                    existingCodes.add(r.getRuleCode().trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        boolean inserted = false;
        for (SqlAuditRule def : buildBuiltInRuleDefinitions(tenantId)) {
            if (!existingCodes.contains(def.getRuleCode().toUpperCase(Locale.ROOT))) {
                try {
                    ruleMapper.insert(def);
                    inserted = true;
                } catch (Exception e) {
                    log.debug("Skip seeding duplicate audit rule {}: {}", def.getRuleCode(), e.getMessage());
                }
            }
        }
        if (inserted || existing == null) {
            return ruleMapper.selectList(new QueryWrapper<SqlAuditRule>().orderByAsc("id"));
        }
        return existing;
    }

    public List<SqlAuditRule> listRules(String category, String edition, String keyword) {
        List<SqlAuditRule> all = ensureDefaultRulesSeeded();
        List<SqlAuditRule> out = new ArrayList<>();
        String catFilter = category != null ? category.trim().toUpperCase(Locale.ROOT) : "";
        String edFilter = edition != null ? edition.trim().toUpperCase(Locale.ROOT) : "";
        String kw = keyword != null ? keyword.trim().toLowerCase(Locale.ROOT) : "";
        for (SqlAuditRule r : all) {
            if (!catFilter.isEmpty() && !"ALL".equals(catFilter) && !catFilter.equalsIgnoreCase(r.getCategory())) {
                continue;
            }
            if (!edFilter.isEmpty() && !"ALL".equals(edFilter) && !edFilter.equalsIgnoreCase(r.getEdition())) {
                continue;
            }
            if (!kw.isEmpty()) {
                boolean hit = (r.getRuleCode() != null && r.getRuleCode().toLowerCase(Locale.ROOT).contains(kw))
                        || (r.getRuleName() != null && r.getRuleName().toLowerCase(Locale.ROOT).contains(kw))
                        || (r.getDescription() != null && r.getDescription().toLowerCase(Locale.ROOT).contains(kw));
                if (!hit) continue;
            }
            out.add(r);
        }
        return out;
    }

    /**
     * 获取当前租户在给定目标环境与数据库类型下处于激活状态的规则列表。
     */
    public List<SqlAuditRule> listEffectiveRules(String dbType, String env) {
        List<SqlAuditRule> all = ensureDefaultRulesSeeded();
        boolean proUnlocked = isProRulesUnlocked();
        String normDb = dbType != null ? dbType.trim().toLowerCase(Locale.ROOT) : "mysql";
        boolean isProd = env == null || env.isBlank() || "PROD".equalsIgnoreCase(env.trim()) || "PRODUCTION".equalsIgnoreCase(env.trim());

        List<SqlAuditRule> effective = new ArrayList<>();
        for (SqlAuditRule r : all) {
            if (r.getEnabled() == null || r.getEnabled() != 1) continue;
            if ("PRO".equalsIgnoreCase(r.getEdition()) && !proUnlocked) continue;
            if (!matchesEnv(r.getEnvScope(), isProd)) continue;
            if (!matchesDbType(r.getDbTypes(), normDb)) continue;
            effective.add(r);
        }
        return effective;
    }

    public SqlAuditRule updateRule(Long id, Map<String, Object> body) {
        SqlAuditRule existing = ruleMapper.selectById(id);
        if (existing == null) {
            throw new BusinessException("A0404", "审核规则不存在: #" + id);
        }
        if ("PRO".equalsIgnoreCase(existing.getEdition()) && !isProRulesUnlocked()) {
            throw new BusinessException("A0403", "该规则属于专业版高级规则库，升级专业版授权后可启用或调整策略");
        }
        if (body.containsKey("enabled")) {
            Object v = body.get("enabled");
            int enabled = (v instanceof Boolean b) ? (b ? 1 : 0) : (Integer.parseInt(String.valueOf(v)) != 0 ? 1 : 0);
            existing.setEnabled(enabled);
        }
        if (body.containsKey("severity") && body.get("severity") != null) {
            String sev = String.valueOf(body.get("severity")).trim().toUpperCase(Locale.ROOT);
            if (!VALID_SEVERITIES.contains(sev)) {
                throw new BusinessException("A0400", "无效严重级别，仅支持 BLOCK / WARN / INFO");
            }
            existing.setSeverity(sev);
        }
        if (body.containsKey("envScope") && body.get("envScope") != null) {
            String scope = String.valueOf(body.get("envScope")).trim().toUpperCase(Locale.ROOT);
            if (!VALID_ENV_SCOPES.contains(scope)) {
                throw new BusinessException("A0400", "无效生效环境，仅支持 ALL / PROD / NON_PROD");
            }
            existing.setEnvScope(scope);
        }
        if (body.containsKey("dbTypes") && body.get("dbTypes") != null) {
            String dbTypes = String.valueOf(body.get("dbTypes")).trim();
            existing.setDbTypes(dbTypes.isEmpty() ? "ALL" : dbTypes);
        }
        if (body.containsKey("paramValue")) {
            String pv = body.get("paramValue") != null ? String.valueOf(body.get("paramValue")).trim() : "";
            if ("CUSTOM".equalsIgnoreCase(existing.getCategory()) && !pv.isEmpty()) {
                validateRegex(pv);
            }
            existing.setParamValue(pv);
        }
        if (body.containsKey("ruleName") && body.get("ruleName") != null && Integer.valueOf(0).equals(existing.getBuiltIn())) {
            String name = String.valueOf(body.get("ruleName")).trim();
            if (!name.isEmpty()) existing.setRuleName(name);
        }
        if (body.containsKey("description") && body.get("description") != null) {
            existing.setDescription(String.valueOf(body.get("description")).trim());
        }
        if (body.containsKey("fixSuggestion") && body.get("fixSuggestion") != null) {
            existing.setFixSuggestion(String.valueOf(body.get("fixSuggestion")).trim());
        }
        existing.setUpdatedAt(new Date());
        ruleMapper.updateById(existing);
        return existing;
    }

    public SqlAuditRule createCustomRule(Map<String, Object> body) {
        if (!isProRulesUnlocked()) {
            throw new BusinessException("A0403", "自定义 SQL 审核规则属于专业版功能，请导入专业版或企业版授权后使用");
        }
        String ruleName = body.get("ruleName") != null ? String.valueOf(body.get("ruleName")).trim() : "";
        String regex = body.get("paramValue") != null ? String.valueOf(body.get("paramValue")).trim() : "";
        if (ruleName.isEmpty()) {
            throw new BusinessException("A0400", "规则名称不能为空");
        }
        if (regex.isEmpty()) {
            throw new BusinessException("A0400", "自定义正则匹配模式不能为空");
        }
        validateRegex(regex);

        String rawCode = body.get("ruleCode") != null ? String.valueOf(body.get("ruleCode")).trim().toUpperCase(Locale.ROOT) : "";
        if (rawCode.isEmpty()) {
            rawCode = "CUSTOM_" + Long.toHexString(System.currentTimeMillis()).toUpperCase(Locale.ROOT);
        } else if (!rawCode.startsWith("CUSTOM_")) {
            rawCode = "CUSTOM_" + rawCode.replaceAll("[^A-Z0-9_]", "_");
        }

        String severity = body.get("severity") != null ? String.valueOf(body.get("severity")).trim().toUpperCase(Locale.ROOT) : "WARN";
        if (!VALID_SEVERITIES.contains(severity)) severity = "WARN";
        String envScope = body.get("envScope") != null ? String.valueOf(body.get("envScope")).trim().toUpperCase(Locale.ROOT) : "ALL";
        if (!VALID_ENV_SCOPES.contains(envScope)) envScope = "ALL";
        String dbTypes = body.get("dbTypes") != null ? String.valueOf(body.get("dbTypes")).trim() : "ALL";
        if (dbTypes.isEmpty()) dbTypes = "ALL";
        String category = body.get("category") != null ? String.valueOf(body.get("category")).trim().toUpperCase(Locale.ROOT) : "CUSTOM";
        if (!VALID_CATEGORIES.contains(category)) category = "CUSTOM";

        SqlAuditRule dup = ruleMapper.selectOne(new QueryWrapper<SqlAuditRule>().eq("rule_code", rawCode).last("LIMIT 1"));
        if (dup != null) {
            throw new BusinessException("A0400", "规则编码已存在: " + rawCode);
        }

        SqlAuditRule rule = SqlAuditRule.builder()
                .tenantId(resolveTenant())
                .ruleCode(rawCode)
                .ruleName(ruleName)
                .category("CUSTOM")
                .edition("PRO")
                .severity(severity)
                .enabled(1)
                .envScope(envScope)
                .dbTypes(dbTypes)
                .paramValue(regex)
                .description(body.get("description") != null ? String.valueOf(body.get("description")).trim() : "企业自定义正则拦截规则")
                .fixSuggestion(body.get("fixSuggestion") != null ? String.valueOf(body.get("fixSuggestion")).trim() : "请根据企业 SQL 规范调整命中该正则的语句写法")
                .builtIn(0)
                .createdAt(new Date())
                .updatedAt(new Date())
                .build();
        ruleMapper.insert(rule);
        return rule;
    }

    public void deleteCustomRule(Long id) {
        SqlAuditRule existing = ruleMapper.selectById(id);
        if (existing == null) {
            throw new BusinessException("A0404", "审核规则不存在");
        }
        if (Integer.valueOf(1).equals(existing.getBuiltIn())) {
            throw new BusinessException("A0400", "系统内置规则不可删除，如不需要请直接关闭开关");
        }
        ruleMapper.deleteById(id);
    }

    private void validateRegex(String regex) {
        if (regex.length() > 240) {
            throw new BusinessException("A0400", "正则表达式长度不能超过 240 个字符");
        }
        try {
            Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
        } catch (PatternSyntaxException e) {
            throw new BusinessException("A0400", "正则表达式语法错误: " + e.getDescription());
        }
    }

    private boolean matchesEnv(String envScope, boolean isProd) {
        if (envScope == null || envScope.isBlank() || "ALL".equalsIgnoreCase(envScope)) return true;
        if ("PROD".equalsIgnoreCase(envScope)) return isProd;
        if ("NON_PROD".equalsIgnoreCase(envScope)) return !isProd;
        return true;
    }

    private boolean matchesDbType(String dbTypes, String normDb) {
        if (dbTypes == null || dbTypes.isBlank() || "ALL".equalsIgnoreCase(dbTypes.trim())) return true;
        for (String token : dbTypes.toLowerCase(Locale.ROOT).split("[,;\\s]+")) {
            if (!token.isEmpty() && (token.equals(normDb) || normDb.contains(token))) {
                return true;
            }
        }
        return false;
    }

    private String resolveTenant() {
        String t = TenantContextHolder.getTenantId();
        return (t == null || t.isBlank() || "public".equalsIgnoreCase(t)) ? "1" : t.trim();
    }

    /**
     * 36 条内置审核规则定义（10 条社区版核心规则 + 26 条专业版深度规则）。
     */
    public static List<SqlAuditRule> buildBuiltInRuleDefinitions(String tenantId) {
        List<SqlAuditRule> list = new ArrayList<>();
        // ==================== 社区版 10 条核心规则 ====================
        list.add(rule(tenantId, "DML_NO_WHERE", "禁止无 WHERE 条件的 UPDATE / DELETE", "DML", "COMMUNITY", "BLOCK", 1, "ALL", "ALL", "",
                "修改或删除语句必须带有明确的 WHERE 过滤条件，防止误更新或误删整表数据。",
                "补充精确的主键或索引 WHERE 过滤条件；若确需清理全表请联系 DBA 评估。"));
        list.add(rule(tenantId, "DML_WHERE_ALWAYS_TRUE", "禁止 WHERE 1=1 等恒真删除/更新条件", "DML", "COMMUNITY", "BLOCK", 1, "ALL", "ALL", "",
                "检测 UPDATE / DELETE 中形如 WHERE 1=1、OR 1=1、WHERE TRUE 的恒真条件。",
                "移除恒真表达式并替换为真实的业务过滤条件。"));
        list.add(rule(tenantId, "DDL_FORBID_DROP_DATABASE", "禁止执行 DROP DATABASE / SCHEMA", "DDL", "COMMUNITY", "BLOCK", 1, "ALL", "ALL", "",
                "严禁通过工单直接删除整个数据库或 Schema，避免灾难性数据丢失。",
                "删库操作属于高危运维动作，请走线下归档与 DBA 专项审批流程。"));
        list.add(rule(tenantId, "DDL_FORBID_DROP_TABLE", "生产环境禁止直接 DROP TABLE", "DDL", "COMMUNITY", "BLOCK", 1, "PROD", "ALL", "",
                "生产环境直接删除业务表风险极高且不可自动逆向恢复。",
                "建议先执行 RENAME TABLE 归档保留观察期，确认无依赖后再由 DBA 清理。"));
        list.add(rule(tenantId, "DDL_FORBID_TRUNCATE", "生产环境禁止 TRUNCATE TABLE", "DDL", "COMMUNITY", "BLOCK", 1, "PROD", "ALL", "",
                "TRUNCATE 属于隐式提交的 DDL 操作，不记录行级回滚镜像且无法回滚。",
                "请改用带 WHERE 条件的可回滚 DELETE 灰度分批清理，或交由 DBA 专项处理。"));
        list.add(rule(tenantId, "DDL_REQUIRE_PRIMARY_KEY", "新建表必须显式定义主键 (PRIMARY KEY)", "DDL", "COMMUNITY", "BLOCK", 1, "ALL", "ALL", "",
                "缺少主键会导致 InnoDB 隐式聚簇索引膨胀、主从复制延迟以及无法精准定位行数据。",
                "为新表添加自增整型或雪花 ID 主键（如 `id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY`）。"));
        list.add(rule(tenantId, "DDL_REQUIRE_TABLE_COMMENT", "新建表必须填写表注释 (COMMENT)", "DDL", "COMMUNITY", "WARN", 1, "ALL", "mysql,tidb,oceanbase", "",
                "清晰的表注释有助于团队理解业务含义与数据资产目录治理。",
                "在 CREATE TABLE 语句末尾补充 `COMMENT='业务表用途说明'`。"));
        list.add(rule(tenantId, "DQL_FORBID_SELECT_STAR", "避免使用 SELECT *", "PERFORMANCE", "COMMUNITY", "WARN", 1, "ALL", "ALL", "",
                "SELECT * 会增加无用字段的网络传输与内存开销，并可能使覆盖索引失效。",
                "显式列出实际需要的字段名，如 `SELECT id, name FROM ...`。"));
        list.add(rule(tenantId, "DML_INSERT_REQUIRE_COLUMNS", "INSERT 语句必须显式指定列名", "DML", "COMMUNITY", "WARN", 1, "ALL", "ALL", "",
                "省略列名的 INSERT 在表结构新增或重排字段时极易引发错位写脏数据或报错。",
                "改写为 `INSERT INTO table_name (col1, col2) VALUES (val1, val2)`。"));
        list.add(rule(tenantId, "SEC_FORBID_GRANT_REVOKE", "变更工单禁止包含 GRANT / REVOKE / CREATE USER", "SECURITY", "COMMUNITY", "BLOCK", 1, "ALL", "ALL", "",
                "数据库账号与权限变更应通过平台【账号权限管理】模块专人管控，禁止混入业务变更 SQL。",
                "移除权限类 DCL 语句，并通过账号权限审批流程单独申请。"));

        // ==================== 专业版 26 条深度规则 ====================
        list.add(rule(tenantId, "DDL_REQUIRE_COLUMN_COMMENT", "新建表字段必须包含 COMMENT 注释", "DDL", "PRO", "WARN", 1, "ALL", "mysql,tidb,oceanbase", "",
                "规范要求表内每个字段都需标注业务含义及枚举值说明。",
                "为缺少注释的列补充 `COMMENT '字段含义说明'`。"));
        list.add(rule(tenantId, "DDL_REQUIRE_UTF8MB4", "MySQL 建表字符集必须使用 utf8mb4", "DDL", "PRO", "WARN", 1, "ALL", "mysql,tidb,oceanbase", "utf8mb4",
                "utf8(utf8mb3) 仅支持 3 字节字符，写入 Emoji 或生僻字会报错截断。",
                "在建表语句末尾显式声明 `DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci`。"));
        list.add(rule(tenantId, "DDL_REQUIRE_INNODB", "MySQL 建表存储引擎必须使用 InnoDB", "DDL", "PRO", "WARN", 1, "ALL", "mysql,oceanbase", "InnoDB",
                "MyISAM 等非事务引擎不支持行锁与崩溃事务恢复，存在数据一致性隐患。",
                "在建表语句中指定 `ENGINE=InnoDB`。"));
        list.add(rule(tenantId, "DDL_FORBID_FOREIGN_KEY", "禁止在在线业务表使用物理外键 (FOREIGN KEY)", "DDL", "PRO", "WARN", 1, "ALL", "ALL", "",
                "物理外键会增加高并发写入的锁竞争并阻碍未来分库分表演进。",
                "移除 FOREIGN KEY 约束，改由应用层事务保证引用完整性。"));
        list.add(rule(tenantId, "DDL_INDEX_NAMING", "索引命名规范校验 (idx_ / uk_)", "NAMING", "PRO", "WARN", 1, "ALL", "ALL", "idx_,uk_",
                "统一索引前缀便于快速识别索引类型：普通索引以 idx_ 开头，唯一索引以 uk_ 开头。",
                "将普通索引重命名为 `idx_<字段名>`，唯一索引重命名为 `uk_<字段名>`。"));
        list.add(rule(tenantId, "DDL_TABLE_NAMING", "表名必须使用小写字母+下划线蛇形命名", "NAMING", "PRO", "WARN", 1, "ALL", "ALL", "^[a-z][a-z0-9_]{1,62}$",
                "跨操作系统迁移时大小写敏感设置差异会导致查询失败，且表名应简洁清晰。",
                "将表名改为小写蛇形命名（字母开头，仅含小写字母、数字和下划线，长度 2~63）。"));
        list.add(rule(tenantId, "DDL_COLUMN_NAMING", "字段名必须使用小写字母+下划线蛇形命名", "NAMING", "PRO", "WARN", 1, "ALL", "ALL", "^[a-z][a-z0-9_]{0,62}$",
                "统一的小写蛇形字段命名可避免 ORM 映射混乱和跨库兼容问题。",
                "将字段名调整为小写字母与下划线组合（如 `user_name`、`created_at`）。"));
        list.add(rule(tenantId, "DDL_MAX_COLUMNS", "单表字段数量上限检查", "DDL", "PRO", "WARN", 1, "ALL", "ALL", "60",
                "过宽的表会降低缓冲池单页可容纳的行数，拖慢扫描与 DDL 变更效率。",
                "超过阈值的字段建议按冷热或业务域垂直拆分至扩展表。"));
        list.add(rule(tenantId, "DDL_MAX_INDEXES", "单表索引数量上限检查", "PERFORMANCE", "PRO", "WARN", 1, "ALL", "ALL", "6",
                "过多索引会显著降低 INSERT/UPDATE/DELETE 写入吞吐并占用额外存储空间。",
                "合并冗余前缀索引，优先使用高区分度的联合索引，控制单表索引总数。"));
        list.add(rule(tenantId, "DDL_FORBID_FLOAT_DOUBLE", "金额与精确小数禁止使用 FLOAT / DOUBLE", "DDL", "PRO", "WARN", 1, "ALL", "ALL", "",
                "IEEE 754 浮点数存在二进制精度丢失问题，严禁用于金额、汇率或精确计量字段。",
                "改用定点数类型 `DECIMAL(18, 2)` 或按最小货币单位使用 `BIGINT`。"));
        list.add(rule(tenantId, "DDL_PREFER_NOT_NULL", "建议为非主键字段声明 NOT NULL", "DDL", "PRO", "INFO", 1, "ALL", "ALL", "",
                "允许 NULL 的列会增加索引存储开销，并在 COUNT/比较/拼接时引入三值逻辑陷阱。",
                "为字段补充 `NOT NULL DEFAULT ''` 或合适的默认零值（时间戳/大文本除外）。"));
        list.add(rule(tenantId, "DDL_VARCHAR_MAX_LENGTH", "VARCHAR 长度上限检查", "DDL", "PRO", "WARN", 1, "ALL", "ALL", "2048",
                "过大的 VARCHAR 定义易触发单行最大字节限制，且排序临时表会按最大宽度分配内存。",
                "将超长字符串列改为 `TEXT`/`MEDIUMTEXT`，或根据真实业务长度收敛 VARCHAR 上限。"));
        list.add(rule(tenantId, "DDL_FORBID_BLOB_TEXT_DEFAULT", "禁止为 TEXT / BLOB / JSON 字段设置字面量默认值", "DDL", "PRO", "BLOCK", 1, "ALL", "mysql", "",
                "MySQL 严格模式下为 TEXT/BLOB 字段指定常量 DEFAULT 会直接报错失败。",
                "移除 TEXT/BLOB 列的 DEFAULT 子句，由业务写入层负责赋初值。"));
        list.add(rule(tenantId, "DDL_FORBID_AUTO_INCREMENT_NON_PK", "自增列 (AUTO_INCREMENT) 应作为主键定义", "DDL", "PRO", "WARN", 1, "ALL", "mysql,tidb,oceanbase", "",
                "非主键自增列在部分引擎中要求单独索引且容易引起运维困惑。",
                "将 AUTO_INCREMENT 列声明为表的主键 `PRIMARY KEY`。"));
        list.add(rule(tenantId, "DDL_FORBID_TRIGGER_PROC", "禁止创建触发器、存储过程与自定义函数", "DDL", "PRO", "WARN", 1, "ALL", "ALL", "",
                "数据库层隐藏逻辑难以做版本管理、单测与性能排查，且 Dry-Run 无法撤销触发器副作用。",
                "将业务逻辑上收至应用服务代码实现。"));
        list.add(rule(tenantId, "DDL_FORBID_VIEW", "不建议在核心业务库创建视图 (CREATE VIEW)", "DDL", "PRO", "INFO", 1, "ALL", "ALL", "",
                "嵌套视图容易导致优化器无法下推过滤条件，引发慢查询。",
                "建议通过明确 SQL 或物化汇总表替代复杂视图。"));
        list.add(rule(tenantId, "DDL_ALTER_DROP_COLUMN", "生产环境 ALTER TABLE DROP COLUMN 高危预警", "DDL", "PRO", "WARN", 1, "PROD", "ALL", "",
                "删除列不可逆且可能导致未下线的旧版本应用代码抛出 Unknown column 异常。",
                "先确认全部应用代码已停止读写该列并完成灰度发布，再安排低峰窗口删列。"));
        list.add(rule(tenantId, "DDL_ALTER_MODIFY_COLUMN", "生产环境 MODIFY / CHANGE COLUMN 锁表预警", "DDL", "PRO", "WARN", 1, "PROD", "mysql,oceanbase", "",
                "修改列类型或缩短长度常触发 ALGORITHM=COPY 重建表，可能造成大表长时间阻塞。",
                "核实表数据量；大表建议启用实例在线无锁变更工具（gh-ost / pt-osc）或夜间低峰执行。"));
        list.add(rule(tenantId, "DDL_ALTER_ADD_INDEX_LOCK", "生产环境大表新增索引建议确认在线 DDL 策略", "PERFORMANCE", "PRO", "INFO", 1, "PROD", "mysql,oceanbase", "",
                "直接 ADD INDEX 在高并发写入期间可能引起 MDL 锁等待。",
                "建议指定 `ALGORITHM=INPLACE, LOCK=NONE` 或配置在线无锁变更工具执行。"));
        list.add(rule(tenantId, "DML_FORBID_UPDATE_ORDER_LIMIT", "带 LIMIT 的 UPDATE / DELETE 建议显式指定 ORDER BY", "DML", "PRO", "WARN", 1, "ALL", "mysql,tidb,oceanbase", "",
                "基于语句复制模式下，缺少 ORDER BY 的 LIMIT 更新可能导致主从数据顺序不一致。",
                "为带 LIMIT 的 UPDATE/DELETE 补充确定性的 `ORDER BY id ASC`。"));
        list.add(rule(tenantId, "DML_DELETE_MULTI_TABLE", "多表关联 UPDATE / DELETE 高危提示", "DML", "PRO", "WARN", 1, "ALL", "ALL", "",
                "多表 JOIN 写入易锁住多张表记录并增加死锁概率，也无法按单主键自动拆批。",
                "尽量先查出目标主键集合，再按单表主键条件分批更新/删除。"));
        list.add(rule(tenantId, "PERF_FORBID_LEADING_WILDCARD", "禁止左模糊匹配 LIKE '%xxx'", "PERFORMANCE", "PRO", "WARN", 1, "ALL", "ALL", "",
                "前导百分号通配符无法利用 B-Tree 索引前缀查找，必然导致全表扫描。",
                "改为右模糊 `LIKE 'xxx%'`，或使用全文索引 / Elasticsearch 进行模糊检索。"));
        list.add(rule(tenantId, "PERF_FORBID_ORDER_BY_RAND", "禁止使用 ORDER BY RAND()", "PERFORMANCE", "PRO", "WARN", 1, "ALL", "ALL", "",
                "ORDER BY RAND() 会对全表所有行生成随机数并创建磁盘临时表排序，CPU 开销极大。",
                "改由应用层按主键范围随机抽样，再通过 `WHERE id IN (...)` 查询。"));
        list.add(rule(tenantId, "PERF_FORBID_NOT_IN", "谨慎使用 NOT IN 子查询", "PERFORMANCE", "PRO", "INFO", 1, "ALL", "ALL", "",
                "当子查询结果包含 NULL 时 NOT IN 会返回空集，且大集合易引发性能退化。",
                "建议改写为 `NOT EXISTS` 或 `LEFT JOIN ... WHERE b.id IS NULL`。"));
        list.add(rule(tenantId, "PERF_OR_IN_WHERE", "WHERE 条件中使用 OR 可能导致索引失效", "PERFORMANCE", "PRO", "INFO", 1, "ALL", "ALL", "",
                "跨列 OR 条件往往无法走单一索引合并，容易退化为全表扫描。",
                "同一字段多值请改为 `IN (...)`，跨列可评估改写为 `UNION ALL`。"));
        list.add(rule(tenantId, "SEC_FORBID_OUTFILE_LOAD", "禁止 INTO OUTFILE / LOAD DATA INFILE", "SECURITY", "PRO", "BLOCK", 1, "ALL", "ALL", "",
                "文件导入导出 SQL 存在服务器本地文件系统读写安全风险。",
                "请使用平台内置的受控数据导出工单或标准客户端导入工具。"));
        return list;
    }

    private static SqlAuditRule rule(String tenantId, String code, String name, String category, String edition,
                                     String severity, int enabled, String envScope, String dbTypes,
                                     String paramValue, String desc, String fix) {
        return SqlAuditRule.builder()
                .tenantId(tenantId)
                .ruleCode(code)
                .ruleName(name)
                .category(category)
                .edition(edition)
                .severity(severity)
                .enabled(enabled)
                .envScope(envScope)
                .dbTypes(dbTypes)
                .paramValue(paramValue)
                .description(desc)
                .fixSuggestion(fix)
                .builtIn(1)
                .createdAt(new Date())
                .updatedAt(new Date())
                .build();
    }
}
