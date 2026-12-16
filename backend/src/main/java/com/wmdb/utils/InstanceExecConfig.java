package com.wmdb.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SqlTicketDetail;
import com.wmdb.service.SqlQueryService;
import lombok.Builder;
import lombok.Data;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 解析数据库实例 instanceConfig 及工单扩展参数中的执行超时、审核行数上限与 Dry-Run 策略。
 */
@Data
@Builder
public class InstanceExecConfig {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Set<String> DDL_VERBS = Set.of(
            "CREATE", "ALTER", "DROP", "TRUNCATE", "RENAME",
            "OPTIMIZE", "ANALYZE", "REPAIR", "COMMENT", "VACUUM", "REINDEX", "CLUSTER"
    );

    /** DML / 常规语句执行超时（秒）；null 表示未配置，0 表示不限时 */
    private Integer dmlTimeoutSec;

    /** DDL 结构变更执行超时（秒）；null 表示未配置（默认 0 不限时），0 表示不限时 */
    private Integer ddlTimeoutSec;

    /** EXPLAIN / 审核单次变更最大影响行数上限；null 表示使用系统默认，<=0 表示不限制 */
    private Integer maxAffectRows;

    /** 是否拦截全表扫描（type=ALL）；null 表示使用系统默认 */
    private Boolean blockFullTableScan;

    /** 预执行（Dry-Run）允许的最大影响行数；null 表示使用系统默认 (1000) */
    private Integer dryRunMaxRows;

    /** 专用预执行测试/沙箱库 JDBC URL（可选，供生产实例隔离执行事务回滚预检） */
    private String dryRunJdbcUrl;

    /** 在线只读查询超时（秒，S3）；null 表示使用系统默认 */
    private Integer readQueryTimeoutSec;

    /** 在线只读查询单次最大行数上限（S3）；null 表示使用系统默认 */
    private Integer maxQueryRows;

    /** 是否开启库表级精细查询授权管控（F2，默认 false 保持向下兼容；开启后非管理员/DBA 须先申请表级临时查询权限） */
    private Boolean requireTableQueryGrant;

    /** 大表无锁在线变更工具（F5：NONE / GH_OST / PT_OSC） */
    private String onlineDdlTool;

    public static InstanceExecConfig parse(DbInstance instance) {
        InstanceExecConfig.InstanceExecConfigBuilder builder = InstanceExecConfig.builder();
        if (instance == null || instance.getInstanceConfig() == null || instance.getInstanceConfig().isBlank()) {
            return builder.build();
        }
        try {
            JsonNode root = MAPPER.readTree(instance.getInstanceConfig());
            if (root == null || !root.isObject()) {
                return builder.build();
            }
            JsonNode exec = root.has("execParams") && root.get("execParams").isObject()
                    ? root.get("execParams")
                    : root;

            Integer dmlTimeout = readInt(exec, "dmlTimeoutSec", "queryTimeout", "executionTimeoutSec");
            Integer ddlTimeout = readInt(exec, "ddlTimeoutSec", "ddlTimeout");
            Integer maxAffectRows = readInt(exec, "maxAffectRows", "maxExplainRows");
            Boolean blockFullScan = readBool(exec, "blockFullTableScan");
            Integer dryRunMaxRows = readInt(exec, "dryRunMaxRows");
            String dryRunJdbcUrl = readText(exec, "dryRunJdbcUrl");
            Integer readQueryTimeoutSec = readInt(exec, "readQueryTimeoutSec", "selectTimeoutSec");
            Integer maxQueryRows = readInt(exec, "maxQueryRows", "maxSelectRows");
            Boolean requireTableQueryGrant = readBool(exec, "requireTableQueryGrant");
            String onlineDdlTool = readText(exec, "onlineDdlTool");

            builder.dmlTimeoutSec(dmlTimeout)
                    .ddlTimeoutSec(ddlTimeout)
                    .maxAffectRows(maxAffectRows)
                    .blockFullTableScan(blockFullScan)
                    .dryRunMaxRows(dryRunMaxRows)
                    .dryRunJdbcUrl(dryRunJdbcUrl)
                    .readQueryTimeoutSec(readQueryTimeoutSec)
                    .maxQueryRows(maxQueryRows)
                    .requireTableQueryGrant(requireTableQueryGrant)
                    .onlineDdlTool(onlineDdlTool);
        } catch (Exception ignored) {
            // 非合法 JSON 时安全回退默认配置
        }
        return builder.build();
    }

    /**
     * 从工单 customFieldValues 中读取单工单级别的超时覆盖（秒，0 表示不限时）
     */
    public static Integer extractTicketTimeoutSec(SqlTicketDetail detail) {
        if (detail == null || detail.getCustomFieldValues() == null || detail.getCustomFieldValues().isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(detail.getCustomFieldValues());
            if (node == null || !node.isObject()) {
                return null;
            }
            Integer val = readInt(node, "executionTimeoutSec", "queryTimeoutSec", "executionTimeout");
            return (val != null && val >= 0) ? val : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 判断单条 SQL 是否为 DDL 或维护类长耗时结构操作（大表加索引/改字段/重建表等）
     */
    public static boolean isDdlStatement(String sql) {
        if (sql == null || sql.isBlank()) {
            return false;
        }
        String stripped = SqlQueryService.stripLeadingComments(sql).trim();
        if (stripped.isEmpty()) {
            return false;
        }
        int i = 0;
        while (i < stripped.length() && Character.isLetter(stripped.charAt(i))) {
            i++;
        }
        if (i == 0) {
            return false;
        }
        String firstWord = stripped.substring(0, i).toUpperCase(Locale.ROOT);
        return DDL_VERBS.contains(firstWord);
    }

    /**
     * 计算单条语句生效的执行超时（秒；0 表示不限时）。
     * 优先级：工单自定义覆盖 > 实例配置 > 全局默认（DDL 默认 0 不限时，DML 默认 300 秒）。
     */
    public static int resolveStatementTimeoutSec(String sql,
                                                 DbInstance instance,
                                                 SqlTicketDetail detail,
                                                 int defaultDmlTimeoutSec,
                                                 int defaultDdlTimeoutSec) {
        Integer ticketOverride = extractTicketTimeoutSec(detail);
        if (ticketOverride != null && ticketOverride >= 0) {
            return ticketOverride;
        }
        InstanceExecConfig cfg = parse(instance);
        if (isDdlStatement(sql)) {
            if (cfg.getDdlTimeoutSec() != null && cfg.getDdlTimeoutSec() >= 0) {
                return cfg.getDdlTimeoutSec();
            }
            return Math.max(0, defaultDdlTimeoutSec);
        }
        if (cfg.getDmlTimeoutSec() != null && cfg.getDmlTimeoutSec() >= 0) {
            return cfg.getDmlTimeoutSec();
        }
        return Math.max(0, defaultDmlTimeoutSec);
    }

    /**
     * 为整张工单的目标数据库连接计算安全的 JDBC socketTimeout（秒；0 表示不限制）。
     * 若工单内任意一条语句为不限时（0），socketTimeout 必须为 0，避免被底层 JDBC socket 超时提前掐断。
     */
    public static int resolveSocketTimeoutSec(List<String> statements,
                                              DbInstance instance,
                                              SqlTicketDetail detail,
                                              int defaultDmlTimeoutSec,
                                              int defaultDdlTimeoutSec) {
        if (statements == null || statements.isEmpty()) {
            return Math.max(60, defaultDmlTimeoutSec > 0 ? defaultDmlTimeoutSec + 30 : 0);
        }
        int maxTimeout = 0;
        boolean hasExecutable = false;
        for (String raw : statements) {
            String single = SqlQueryService.stripLeadingComments(raw);
            if (single.isEmpty()) {
                continue;
            }
            hasExecutable = true;
            int t = resolveStatementTimeoutSec(single, instance, detail, defaultDmlTimeoutSec, defaultDdlTimeoutSec);
            if (t == 0) {
                return 0;
            }
            if (t > maxTimeout) {
                maxTimeout = t;
            }
        }
        if (!hasExecutable) {
            return 60;
        }
        return Math.max(maxTimeout + 30, 60);
    }

    private static Integer readInt(JsonNode node, String... keys) {
        for (String k : keys) {
            if (node.has(k) && !node.get(k).isNull()) {
                JsonNode v = node.get(k);
                if (v.isNumber()) {
                    return v.asInt();
                }
                if (v.isTextual()) {
                    String s = v.asText().trim();
                    if (!s.isEmpty()) {
                        try {
                            return Integer.parseInt(s);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
        }
        return null;
    }

    private static Boolean readBool(JsonNode node, String key) {
        if (node.has(key) && !node.get(key).isNull()) {
            JsonNode v = node.get(key);
            if (v.isBoolean()) {
                return v.asBoolean();
            }
            if (v.isTextual()) {
                String s = v.asText().trim().toLowerCase(Locale.ROOT);
                if ("true".equals(s)) return true;
                if ("false".equals(s)) return false;
            }
        }
        return null;
    }

    private static String readText(JsonNode node, String key) {
        if (node.has(key) && !node.get(key).isNull()) {
            String s = node.get(key).asText("").trim();
            return s.isEmpty() ? null : s;
        }
        return null;
    }
}
