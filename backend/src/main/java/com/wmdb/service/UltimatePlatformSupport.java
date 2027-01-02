package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.*;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.rollback.SqlLiteral;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * {@link UltimatePlatformService} 纯函数解析、SQL 构造、报表/笔记本渲染与逻辑复制解码辅助支撑类（V17 模块化拆分）。
 */
final class UltimatePlatformSupport {

    private static final Pattern NUMBER_LITERAL_PATTERN = Pattern.compile("^-?\\d+(?:\\.\\d+)?$");
    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}(?:[ T]\\d{2}:\\d{2}:\\d{2})?$");
    private static final Pattern CELL_REF_PATTERN = Pattern.compile("\\$cell_([1-9]\\d{0,3})\\b");
    private static final Pattern TEST_DECODING_DELETE_PATTERN = Pattern.compile(
            "(?i)table\\s+(?:[A-Za-z0-9_$]+\\.)?([A-Za-z0-9_$]+):\\s*DELETE:\\s*([A-Za-z0-9_$]+)\\[[^\\]]+\\]:(.+)");
    private static final Pattern MYSQL_BINLOG_DELETE_HDR = Pattern.compile(
            "(?i)^###\\s+DELETE\\s+FROM\\s+(?:[`\"]?[A-Za-z0-9_$]+[`\"]?\\.)?[`\"]?([A-Za-z0-9_$]+)[`\"]?");
    private static final int MAX_UPSTREAM_CTE_ROWS = 200;

    private UltimatePlatformSupport() {
    }

    // =========================================================================
    // 1. PostgreSQL pgoutput / wal2json / test_decoding / MySQL Binlog 逻辑事件提取
    // =========================================================================

    static List<UltimatePlatformService.LogicalDeleteEvent> parseLogicalSlotDeletes(List<String> rawEvents) {
        if (rawEvents == null || rawEvents.isEmpty()) {
            return Collections.emptyList();
        }
        List<UltimatePlatformService.LogicalDeleteEvent> out = new ArrayList<>();
        String pendingMysqlTable = null;
        boolean inWhere = false;

        for (String raw : rawEvents) {
            if (raw == null || raw.isBlank()) continue;
            String trimmed = raw.trim();

            // 1. pgoutput:<base64> 二进制帧解码（委托 PostgresLogicalDecodingParser）
            if (trimmed.regionMatches(true, 0, "pgoutput:", 0, 9)) {
                String b64 = trimmed.substring(9).trim();
                PostgresLogicalDecodingParser.PgDecodeSummary decoded =
                        PostgresLogicalDecodingParser.decodePgOutputBase64(b64);
                for (PostgresLogicalDecodingParser.UnifiedRowChange ch : decoded.rowChanges()) {
                    if ("DELETE".equalsIgnoreCase(ch.operationType()) && !ch.beforeRow().isEmpty()) {
                        String pkCol = !ch.primaryKeyColumns().isEmpty()
                                ? ch.primaryKeyColumns().get(0)
                                : ch.beforeRow().keySet().iterator().next();
                        out.add(new UltimatePlatformService.LogicalDeleteEvent(
                                ch.tableName(), pkCol, ch.beforeRow().get(pkCol), "PGOUTPUT"));
                    }
                }
                continue;
            }

            // 2. wal2json v1 / v2 JSON 格式（委托 PostgresLogicalDecodingParser）
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                try {
                    PostgresLogicalDecodingParser.PgDecodeSummary decoded =
                            PostgresLogicalDecodingParser.decodeWal2Json(trimmed);
                    for (PostgresLogicalDecodingParser.UnifiedRowChange ch : decoded.rowChanges()) {
                        if ("DELETE".equalsIgnoreCase(ch.operationType()) && !ch.beforeRow().isEmpty()) {
                            String pkCol = !ch.primaryKeyColumns().isEmpty()
                                    ? ch.primaryKeyColumns().get(0)
                                    : ch.beforeRow().keySet().iterator().next();
                            out.add(new UltimatePlatformService.LogicalDeleteEvent(
                                    ch.tableName(), pkCol, ch.beforeRow().get(pkCol), "WAL2JSON"));
                        }
                    }
                    continue;
                } catch (Exception ignored) {
                }
            }

            // 3. PostgreSQL test_decoding 格式
            Matcher tdMatcher = TEST_DECODING_DELETE_PATTERN.matcher(trimmed);
            if (tdMatcher.find()) {
                String tbl = tdMatcher.group(1);
                String pkCol = tdMatcher.group(2);
                String rawVal = tdMatcher.group(3).trim().split("\\s+")[0];
                if (rawVal.startsWith("'") && rawVal.endsWith("'") && rawVal.length() >= 2) {
                    rawVal = rawVal.substring(1, rawVal.length() - 1);
                }
                Object typed = NUMBER_LITERAL_PATTERN.matcher(rawVal).matches() && !rawVal.contains(".")
                        ? Long.parseLong(rawVal) : rawVal;
                out.add(new UltimatePlatformService.LogicalDeleteEvent(tbl, pkCol, typed, "TEST_DECODING"));
                continue;
            }

            // 4. MySQL ROW Binlog DELETE 文本片段
            for (String line : trimmed.split("\\r?\\n")) {
                String l = line.trim();
                Matcher hm = MYSQL_BINLOG_DELETE_HDR.matcher(l);
                if (hm.find()) {
                    pendingMysqlTable = hm.group(1);
                    inWhere = false;
                } else if ("### WHERE".equalsIgnoreCase(l)) {
                    inWhere = true;
                } else if (pendingMysqlTable != null && inWhere && l.matches("^###\\s+@1=.*")) {
                    String valStr = l.replaceFirst("^###\\s+@1=", "").trim();
                    int commentIdx = valStr.indexOf(" /*");
                    if (commentIdx >= 0) valStr = valStr.substring(0, commentIdx).trim();
                    if (valStr.startsWith("'") && valStr.endsWith("'") && valStr.length() >= 2) {
                        valStr = valStr.substring(1, valStr.length() - 1);
                    }
                    Object typed = NUMBER_LITERAL_PATTERN.matcher(valStr).matches() && !valStr.contains(".")
                            ? Long.parseLong(valStr) : valStr;
                    out.add(new UltimatePlatformService.LogicalDeleteEvent(pendingMysqlTable, "id", typed, "MYSQL_ROW_BINLOG"));
                    pendingMysqlTable = null;
                    inWhere = false;
                }
            }
        }
        return out;
    }

    static List<PostgresLogicalDecodingParser.UnifiedRowChange> extractPgLogicalChangesFromOpts(Map<String, Object> opts) {
        if (opts == null || opts.isEmpty()) {
            return Collections.emptyList();
        }
        List<PostgresLogicalDecodingParser.UnifiedRowChange> out = new ArrayList<>();
        String pgoutputB64 = str(opts.get("pgoutputBase64"));
        if (!pgoutputB64.isEmpty()) {
            out.addAll(PostgresLogicalDecodingParser.decodePgOutputBase64(pgoutputB64).rowChanges());
        }
        Object wal2jsonObj = opts.get("wal2jsonEvents");
        if (wal2jsonObj instanceof String ws && !ws.isBlank()) {
            out.addAll(PostgresLogicalDecodingParser.decodeWal2Json(ws).rowChanges());
        } else if (wal2jsonObj instanceof List<?> wl) {
            for (Object item : wl) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.addAll(PostgresLogicalDecodingParser.decodeWal2Json(String.valueOf(item)).rowChanges());
                }
            }
        }
        return out;
    }

    static String captureSourceCheckpoint(Connection conn, String dbType, long fallbackEpochMs) {
        String type = dbType != null ? dbType.toLowerCase(Locale.ROOT) : "mysql";
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(5);
            if ("mysql".equals(type) || "mariadb".equals(type) || "tidb".equals(type) || "oceanbase".equals(type)) {
                for (String probe : List.of("SHOW MASTER STATUS", "SHOW BINARY LOG STATUS")) {
                    try (ResultSet rs = stmt.executeQuery(probe)) {
                        if (rs.next()) {
                            String file = rs.getString(1);
                            String pos = rs.getString(2);
                            if (file != null && !file.isBlank() && pos != null && !pos.isBlank()) {
                                return "mysql-binlog:" + file.trim() + ":" + pos.trim();
                            }
                        }
                    } catch (SQLException ignored) {
                    }
                }
            } else if ("postgresql".equals(type) || "postgres".equals(type) || "opengauss".equals(type) || "kingbase".equals(type)) {
                try (ResultSet rs = stmt.executeQuery("SELECT pg_current_wal_lsn()::text")) {
                    if (rs.next()) {
                        String lsn = rs.getString(1);
                        if (lsn != null && !lsn.isBlank()) {
                            return "pg-wal:" + lsn.trim();
                        }
                    }
                } catch (SQLException ignored) {
                }
            } else if ("oracle".equals(type) || "dameng".equals(type)) {
                try (ResultSet rs = stmt.executeQuery("SELECT CURRENT_SCN FROM V$DATABASE")) {
                    if (rs.next()) {
                        String scn = rs.getString(1);
                        if (scn != null && !scn.isBlank()) {
                            return "scn:" + scn.trim();
                        }
                    }
                } catch (SQLException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return "ts:" + fallbackEpochMs;
    }

    // =========================================================================
    // 2. 版本化迁移文件名解析与语义版本比较
    // =========================================================================

    static UltimatePlatformService.ParsedMigrationFile parseMigrationFilename(String scriptName) {
        if (scriptName == null || scriptName.isBlank()) {
            throw new BusinessException("A0400", "迁移脚本文件名不能为空");
        }
        String trimmed = scriptName.trim();
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String baseName = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;

        Matcher m = UltimatePlatformService.MIGRATION_FILE_PATTERN.matcher(baseName);
        if (m.matches()) {
            int major = Integer.parseInt(m.group(1));
            int minor = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
            int patch = m.group(3) != null ? Integer.parseInt(m.group(3)) : 0;
            String versionTag = formatVersionTag(major, m.group(2), m.group(3));
            String description = m.group(4).trim().replace('_', ' ');
            return new UltimatePlatformService.ParsedMigrationFile(versionTag, major, minor, patch, description, "VERSIONED");
        }

        Matcher rm = UltimatePlatformService.REPEATABLE_MIGRATION_PATTERN.matcher(baseName);
        if (rm.matches()) {
            String rawDesc = rm.group(1).trim();
            String slug = rawDesc.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9\\u4e00-\\u9fa5]+", "_")
                    .replaceAll("^_+|_+$", "");
            if (slug.isEmpty()) slug = "repeatable";
            String versionTag = "R__" + (slug.length() > 56 ? slug.substring(0, 56) : slug);
            return new UltimatePlatformService.ParsedMigrationFile(versionTag, 0, 0, 0, rawDesc.replace('_', ' '), "REPEATABLE");
        }

        Matcher um = UltimatePlatformService.UNDO_MIGRATION_PATTERN.matcher(baseName);
        if (um.matches()) {
            int major = Integer.parseInt(um.group(1));
            int minor = um.group(2) != null ? Integer.parseInt(um.group(2)) : 0;
            int patch = um.group(3) != null ? Integer.parseInt(um.group(3)) : 0;
            String versionTag = "U" + formatVersionTag(major, um.group(2), um.group(3));
            String description = um.group(4).trim().replace('_', ' ');
            return new UltimatePlatformService.ParsedMigrationFile(versionTag, major, minor, patch, description, "UNDO");
        }

        throw new BusinessException("A0400",
                "迁移脚本文件名 [" + baseName + "] 不符合版本规范 V<ver>__<desc>.sql、R__<desc>.sql 或 U<ver>__<desc>.sql");
    }

    private static String formatVersionTag(int major, String minorGrp, String patchGrp) {
        if (patchGrp != null) {
            return major + "." + Integer.parseInt(minorGrp) + "." + Integer.parseInt(patchGrp);
        }
        if (minorGrp != null) {
            return major + "." + Integer.parseInt(minorGrp);
        }
        return String.valueOf(major);
    }

    static String inferMigrationType(String versionTag, String scriptName) {
        if (versionTag != null) {
            if (versionTag.startsWith("R__") || versionTag.startsWith("r__")) return "REPEATABLE";
            if (versionTag.startsWith("U") || versionTag.startsWith("u")) return "UNDO";
        }
        if (scriptName != null) {
            String base = scriptName.contains("/") ? scriptName.substring(scriptName.lastIndexOf('/') + 1) : scriptName;
            if (UltimatePlatformService.REPEATABLE_MIGRATION_PATTERN.matcher(base).matches()) return "REPEATABLE";
            if (UltimatePlatformService.UNDO_MIGRATION_PATTERN.matcher(base).matches()) return "UNDO";
        }
        return "VERSIONED";
    }

    static String computeCrc32Hex(String sql) {
        String normalized = (sql == null ? "" : sql).replace("\r\n", "\n").replace("\r", "\n");
        CRC32 crc32 = new CRC32();
        crc32.update(normalized.getBytes(StandardCharsets.UTF_8));
        return String.format(Locale.ROOT, "%08X", crc32.getValue());
    }

    static int compareSemanticVersion(String v1, String v2) {
        boolean r1 = v1 != null && (v1.startsWith("R__") || v1.startsWith("r__"));
        boolean r2 = v2 != null && (v2.startsWith("R__") || v2.startsWith("r__"));
        if (r1 && r2) return v1.compareToIgnoreCase(v2);
        if (r1) return 1;
        if (r2) return -1;

        int[] a = parseVersionParts(v1);
        int[] b = parseVersionParts(v2);
        int len = Math.max(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int av = i < a.length ? a[i] : 0;
            int bv = i < b.length ? b[i] : 0;
            if (av != bv) {
                return Integer.compare(av, bv);
            }
        }
        boolean u1 = v1 != null && (v1.startsWith("U") || v1.startsWith("u"));
        boolean u2 = v2 != null && (v2.startsWith("U") || v2.startsWith("u"));
        return Boolean.compare(u1, u2);
    }

    private static int[] parseVersionParts(String versionTag) {
        if (versionTag == null || versionTag.isBlank()) {
            return new int[]{0, 0, 0};
        }
        String clean = versionTag.trim();
        if (clean.startsWith("V") || clean.startsWith("v") || clean.startsWith("U") || clean.startsWith("u")) {
            clean = clean.substring(1);
        }
        String[] parts = clean.split("[._]");
        int[] nums = new int[Math.max(3, parts.length)];
        for (int i = 0; i < parts.length; i++) {
            try {
                nums[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException ignored) {
                nums[i] = 0;
            }
        }
        return nums;
    }

    // =========================================================================
    // 3. 流量回放执行计划分析与操作卡片参数编译
    // =========================================================================

    static String extractExplainAccessType(String dbType, List<Map<String, Object>> explainRows) {
        if (explainRows == null || explainRows.isEmpty()) return "UNKNOWN";
        String type = dbType != null ? dbType.toLowerCase(Locale.ROOT) : "mysql";
        boolean sawFullScan = false;
        String bestObserved = "UNKNOWN";

        for (Map<String, Object> row : explainRows) {
            if (row == null) continue;
            if ("postgresql".equals(type) || "postgres".equals(type) || "opengauss".equals(type) || "kingbase".equals(type)) {
                for (Object val : row.values()) {
                    if (val == null) continue;
                    String line = String.valueOf(val);
                    if (line.contains("Seq Scan")) {
                        sawFullScan = true;
                        bestObserved = "Seq Scan";
                    } else if (!sawFullScan && (line.contains("Index Only Scan") || line.contains("Index Scan") || line.contains("Bitmap Index Scan"))) {
                        bestObserved = line.contains("Index Only Scan") ? "Index Only Scan"
                                : (line.contains("Bitmap Index Scan") ? "Bitmap Index Scan" : "Index Scan");
                    }
                }
            } else {
                Object accessObj = getRowValueIgnoreCase(row, "type");
                if (accessObj != null) {
                    String acc = String.valueOf(accessObj).trim();
                    if ("ALL".equalsIgnoreCase(acc)) {
                        sawFullScan = true;
                        bestObserved = "ALL";
                    } else if (!sawFullScan && !acc.isEmpty()) {
                        bestObserved = acc;
                    }
                }
                for (Object val : row.values()) {
                    if (val != null && String.valueOf(val).toUpperCase(Locale.ROOT).contains("TABLE ACCESS FULL")) {
                        sawFullScan = true;
                        bestObserved = "TABLE ACCESS FULL";
                    }
                }
            }
        }
        return bestObserved;
    }

    static boolean isFullScanRegression(String sourceAccessType, String targetAccessType) {
        if (sourceAccessType == null || targetAccessType == null) return false;
        if ("UNKNOWN".equalsIgnoreCase(sourceAccessType) || "UNKNOWN".equalsIgnoreCase(targetAccessType)) return false;
        return !isFullTableScanAccess(sourceAccessType) && isFullTableScanAccess(targetAccessType);
    }

    private static boolean isFullTableScanAccess(String accessType) {
        String up = accessType.trim().toUpperCase(Locale.ROOT);
        return "ALL".equals(up) || up.contains("SEQ SCAN") || up.contains("TABLE ACCESS FULL") || up.contains("FULL_SCAN");
    }

    static long computePercentile(List<Long> sortedValues, int percentile) {
        if (sortedValues == null || sortedValues.isEmpty()) {
            return 0L;
        }
        int clamped = Math.min(100, Math.max(1, percentile));
        int idx = (int) Math.ceil((clamped / 100.0d) * sortedValues.size()) - 1;
        idx = Math.min(sortedValues.size() - 1, Math.max(0, idx));
        return sortedValues.get(idx);
    }

    static UltimatePlatformService.CompiledPreparedSql compileNamedSqlToPrepared(String namedSql) {
        if (namedSql == null || namedSql.isBlank()) {
            throw new BusinessException("A0400", "参数化 SQL 模板不能为空");
        }
        StringBuilder out = new StringBuilder(namedSql.length());
        List<String> params = new ArrayList<>();
        int len = namedSql.length();
        int i = 0;
        while (i < len) {
            char c = namedSql.charAt(i);
            if (c == '-' && i + 1 < len && namedSql.charAt(i + 1) == '-') {
                int start = i;
                i += 2;
                while (i < len && namedSql.charAt(i) != '\n') i++;
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '#') {
                int start = i;
                i++;
                while (i < len && namedSql.charAt(i) != '\n') i++;
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '/' && i + 1 < len && namedSql.charAt(i + 1) == '*') {
                int start = i;
                i += 2;
                while (i + 1 < len && !(namedSql.charAt(i) == '*' && namedSql.charAt(i + 1) == '/')) i++;
                i = Math.min(len, i + 2);
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                char quote = c;
                int start = i++;
                while (i < len) {
                    char ch = namedSql.charAt(i);
                    if (ch == '\\' && quote != '`' && i + 1 < len) { i += 2; continue; }
                    if (ch == quote) {
                        if (i + 1 < len && namedSql.charAt(i + 1) == quote) { i += 2; continue; }
                        i++;
                        break;
                    }
                    i++;
                }
                out.append(namedSql, start, i);
                continue;
            }
            if (c == ':' && i + 1 < len && namedSql.charAt(i + 1) == ':') {
                out.append("::");
                i += 2;
                continue;
            }
            if (c == ':' && i + 1 < len && isParamStartChar(namedSql.charAt(i + 1))) {
                int start = i + 1;
                int end = start + 1;
                while (end < len && isParamPartChar(namedSql.charAt(end))) end++;
                params.add(namedSql.substring(start, end));
                out.append('?');
                i = end;
                continue;
            }
            out.append(c);
            i++;
        }
        return new UltimatePlatformService.CompiledPreparedSql(out.toString(), params);
    }

    static Object validateAndConvertCardParam(Map<String, Object> fieldDef, Object rawVal) {
        String name = str(fieldDef.get("name"));
        String type = str(fieldDef.get("type")).isEmpty() ? "string" : str(fieldDef.get("type")).toLowerCase(Locale.ROOT);
        boolean required = fieldDef.get("required") == null || Boolean.parseBoolean(String.valueOf(fieldDef.get("required")));

        if (rawVal == null || String.valueOf(rawVal).trim().isEmpty()) {
            if (required) {
                throw new BusinessException("A0400", "缺少必填表单参数 [" + name + "]");
            }
            return null;
        }
        String s = String.valueOf(rawVal);
        if (s.indexOf('\0') >= 0) {
            throw new BusinessException("A0400", "参数 [" + name + "] 包含非法空字节");
        }
        if (s.length() > 512) {
            throw new BusinessException("A0400", "参数 [" + name + "] 长度超出上限 512");
        }
        String regex = str(fieldDef.get("regex"));
        if (!regex.isEmpty() && !Pattern.compile(regex).matcher(s).matches()) {
            throw new BusinessException("A0400", "参数 [" + name + "] 未通过格式校验规则");
        }

        return switch (type) {
            case "number", "integer", "decimal" -> {
                String trimmed = s.trim();
                if (!NUMBER_LITERAL_PATTERN.matcher(trimmed).matches()) {
                    throw new BusinessException("A0400", "数值参数 [" + name + "] 仅允许合法数字");
                }
                yield trimmed.contains(".") ? new BigDecimal(trimmed) : Long.parseLong(trimmed);
            }
            case "enum" -> {
                List<String> allowed = extractStringList(fieldDef.get("options"));
                if (!allowed.isEmpty() && !allowed.contains(s.trim())) {
                    throw new BusinessException("A0400", "枚举参数 [" + name + "] 取值不在允许列表范围内");
                }
                yield s.trim();
            }
            case "date", "datetime" -> {
                String trimmed = s.trim();
                if (!ISO_DATE_PATTERN.matcher(trimmed).matches()) {
                    throw new BusinessException("A0400", "日期参数 [" + name + "] 必须为 YYYY-MM-DD 或 YYYY-MM-DD HH:mm:ss 格式");
                }
                yield trimmed;
            }
            default -> s;
        };
    }

    static void validateGovernedPatchTemplate(String sampleSql, String dbType) {
        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> stmts;
        try {
            stmts = SQLUtils.parseStatements(sampleSql, druidType);
        } catch (Exception ex) {
            throw new BusinessException("A0400", "单行订正 SQL 模板语法不合法，请检查后重试");
        }
        if (stmts == null || stmts.size() != 1) {
            throw new BusinessException("A0403", "安全拦截：运营订正卡片仅允许单条受控语句");
        }
        SQLStatement stmt = stmts.get(0);
        if (stmt instanceof SQLUpdateStatement upd) {
            if (upd.getWhere() == null) {
                throw new BusinessException("A0403", "安全拦截：运营订正 UPDATE 语句必须包含明确的 WHERE 定位条件");
            }
        } else if (stmt instanceof SQLDeleteStatement del) {
            if (del.getWhere() == null) {
                throw new BusinessException("A0403", "安全拦截：运营订正 DELETE 语句必须包含明确的 WHERE 定位条件");
            }
        } else {
            throw new BusinessException("A0403", "安全拦截：APPROVED_PATCH 操作卡片仅允许单条带 WHERE 条件的 UPDATE 或 DELETE 语句");
        }
    }

    static String renderSampleSqlForValidation(String namedSql, List<Map<String, Object>> fieldDefs, SqlDialect dialect) {
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        if (fieldDefs != null) {
            for (Map<String, Object> f : fieldDefs) {
                String n = str(f.get("name"));
                if (!n.isEmpty()) byName.put(n, f);
            }
        }
        Map<String, Object> dummyVals = new LinkedHashMap<>();
        UltimatePlatformService.CompiledPreparedSql compiled = compileNamedSqlToPrepared(namedSql);
        for (String p : compiled.paramNames()) {
            Map<String, Object> f = byName.get(p);
            String type = f != null ? str(f.get("type")).toLowerCase(Locale.ROOT) : "string";
            if ("number".equals(type) || "integer".equals(type) || "decimal".equals(type)) {
                dummyVals.put(p, 1L);
            } else if ("date".equals(type)) {
                dummyVals.put(p, "2026-01-01");
            } else {
                dummyVals.put(p, "sample");
            }
        }
        return renderGovernedPatchSql(namedSql, dummyVals, dialect);
    }

    static String renderGovernedPatchSql(String namedSql, Map<String, Object> typedValues, SqlDialect dialect) {
        StringBuilder out = new StringBuilder(namedSql.length() + 32);
        int len = namedSql.length();
        int i = 0;
        while (i < len) {
            char c = namedSql.charAt(i);
            if (c == '-' && i + 1 < len && namedSql.charAt(i + 1) == '-') {
                int start = i;
                i += 2;
                while (i < len && namedSql.charAt(i) != '\n') i++;
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '#') {
                int start = i++;
                while (i < len && namedSql.charAt(i) != '\n') i++;
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '/' && i + 1 < len && namedSql.charAt(i + 1) == '*') {
                int start = i;
                i += 2;
                while (i + 1 < len && !(namedSql.charAt(i) == '*' && namedSql.charAt(i + 1) == '/')) i++;
                i = Math.min(len, i + 2);
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                char q = c;
                int start = i++;
                while (i < len) {
                    char ch = namedSql.charAt(i);
                    if (ch == '\\' && q != '`' && i + 1 < len) { i += 2; continue; }
                    if (ch == q) {
                        if (i + 1 < len && namedSql.charAt(i + 1) == q) { i += 2; continue; }
                        i++;
                        break;
                    }
                    i++;
                }
                out.append(namedSql, start, i);
                continue;
            }
            if (c == ':' && i + 1 < len && namedSql.charAt(i + 1) == ':') {
                out.append("::");
                i += 2;
                continue;
            }
            if (c == ':' && i + 1 < len && isParamStartChar(namedSql.charAt(i + 1))) {
                int start = i + 1;
                int end = start + 1;
                while (end < len && isParamPartChar(namedSql.charAt(end))) end++;
                String pName = namedSql.substring(start, end);
                out.append(SqlLiteral.of(typedValues.get(pName), dialect));
                i = end;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    // =========================================================================
    // 4. SQL 笔记本上游 CTE 展开、离线 HTML 报告渲染与虚拟外键推断
    // =========================================================================

    static UltimatePlatformService.ResolvedNotebookSql resolveNotebookUpstreamRefs(
            String sql,
            Map<String, Map<String, Object>> upstreamResults,
            SqlDialect dialect) {
        if (sql == null || sql.isBlank()) {
            throw new BusinessException("A0400", "SQL 单元格内容不能为空");
        }
        LinkedHashSet<String> refs = new LinkedHashSet<>();
        Matcher matcher = CELL_REF_PATTERN.matcher(sql);
        while (matcher.find()) {
            refs.add("cell_" + matcher.group(1));
        }
        if (refs.isEmpty()) {
            return new UltimatePlatformService.ResolvedNotebookSql(sql.trim(), Collections.emptyList());
        }

        List<String> cteClauses = new ArrayList<>();
        String rewritten = sql.trim();

        for (String cellKey : refs) {
            Map<String, Object> upstream = upstreamResults != null ? upstreamResults.get(cellKey) : null;
            if (upstream == null) {
                throw new BusinessException("A0400", "上游单元格 $" + cellKey + " 尚未运行，请先执行上游单元格后再运行当前块");
            }
            List<String> cols = extractStringList(upstream.get("columns"));
            List<Map<String, Object>> rows = new ArrayList<>();
            if (upstream.get("rows") instanceof List<?> rawRows) {
                for (Object item : rawRows) {
                    if (item instanceof Map<?, ?> m) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                        rows.add(copy);
                        if (rows.size() >= MAX_UPSTREAM_CTE_ROWS) break;
                    }
                }
            }
            if (cols.isEmpty() && !rows.isEmpty()) {
                cols = new ArrayList<>(rows.get(0).keySet());
            }
            if (cols.isEmpty()) {
                throw new BusinessException("A0400", "上游单元格 $" + cellKey + " 缺少可用列结构");
            }
            for (String col : cols) {
                UltimatePlatformService.validateSafeIdentifier(col, "上游结果列名");
            }

            String cteName = "_pacer_" + cellKey;
            StringBuilder cteBody = new StringBuilder();
            if (rows.isEmpty()) {
                cteBody.append("SELECT ");
                for (int i = 0; i < cols.size(); i++) {
                    if (i > 0) cteBody.append(", ");
                    cteBody.append("NULL AS ").append(dialect.quoteIdentifier(cols.get(i)));
                }
                cteBody.append(" WHERE 1 = 0");
            } else {
                for (int r = 0; r < rows.size(); r++) {
                    if (r > 0) cteBody.append(" UNION ALL ");
                    cteBody.append("SELECT ");
                    Map<String, Object> row = rows.get(r);
                    for (int c = 0; c < cols.size(); c++) {
                        if (c > 0) cteBody.append(", ");
                        String colName = cols.get(c);
                        Object val = row.get(colName);
                        String lit = (val == null || "NULL".equals(val)) ? "NULL" : SqlLiteral.of(val, dialect);
                        cteBody.append(lit).append(" AS ").append(dialect.quoteIdentifier(colName));
                    }
                }
            }
            cteClauses.add(cteName + " AS (" + cteBody + ")");
            rewritten = rewritten.replaceAll("\\$" + Pattern.quote(cellKey) + "\\b", cteName);
        }

        String prefix = String.join(", ", cteClauses);
        String stripped = SqlQueryService.stripLeadingComments(rewritten);
        String finalSql = stripped.toUpperCase(Locale.ROOT).startsWith("WITH ")
                ? ("WITH " + prefix + ", " + stripped.substring(5).trim())
                : ("WITH " + prefix + " " + stripped);
        return new UltimatePlatformService.ResolvedNotebookSql(finalSql, new ArrayList<>(refs));
    }

    static String renderNotebookStandaloneHtml(SqlNotebookDoc doc, List<Map<String, Object>> cells) {
        String title = escapeHtml(nz(doc.getTitle()));
        String desc = escapeHtml(nz(doc.getDescription()));
        String author = escapeHtml(nz(doc.getCreatedByName()));
        String tags = escapeHtml(nz(doc.getTags()));
        String exportedAt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());

        StringBuilder sb = new StringBuilder(4096);
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                .append("<title>").append(title).append(" - 数据分析报告</title>")
                .append("<style>")
                .append("body{margin:0;padding:32px;background:#f8fafc;color:#0f172a;font-family:-apple-system,BlinkMacSystemFont,'PingFang SC','Microsoft YaHei',sans-serif;line-height:1.6;}")
                .append(".container{max-width:1040px;margin:0 auto;background:#ffffff;border:1px solid #e2e8f0;border-radius:14px;overflow:hidden;box-shadow:0 8px 24px rgba(15,23,42,.05);}")
                .append(".hero{background:#0f172a;color:#f8fafc;padding:28px 32px;}")
                .append(".hero h1{margin:0 0 8px;font-size:24px;font-weight:700;}")
                .append(".meta{font-size:12px;color:#cbd5e1;display:flex;gap:16px;flex-wrap:wrap;}")
                .append(".body{padding:24px 32px;display:flex;flex-direction:column;gap:20px;}")
                .append(".cell{border:1px solid #e2e8f0;border-radius:10px;padding:18px 20px;background:#ffffff;}")
                .append(".cell-head{font-size:12px;font-weight:700;color:#475569;text-transform:uppercase;letter-spacing:.5px;margin-bottom:10px;display:flex;justify-content:space-between;}")
                .append("pre{margin:0;padding:14px;background:#0f172a;color:#e2e8f0;border-radius:8px;overflow-x:auto;font-size:13px;font-family:ui-monospace,SFMono-Regular,Consolas,monospace;}")
                .append("table{width:100%;border-collapse:collapse;margin-top:12px;font-size:13px;}")
                .append("th,td{border:1px solid #e2e8f0;padding:8px 10px;text-align:left;vertical-align:top;}")
                .append("th{background:#f1f5f9;font-weight:600;color:#334155;}")
                .append(".md-block{font-size:14px;color:#1e293b;white-space:pre-wrap;}")
                .append(".badge{display:inline-block;padding:2px 8px;border-radius:999px;background:#e0f2fe;color:#0369a1;font-size:11px;}")
                .append(".footer{padding:16px 32px;background:#f1f5f9;border-top:1px solid #e2e8f0;font-size:12px;color:#64748b;text-align:center;}")
                .append("</style></head><body><div class=\"container\">")
                .append("<div class=\"hero\"><h1>").append(title).append("</h1>");
        if (!desc.isEmpty()) {
            sb.append("<p style=\"margin:0 0 10px;color:#e2e8f0;font-size:14px;\">").append(desc).append("</p>");
        }
        sb.append("<div class=\"meta\"><span>作者：").append(author.isEmpty() ? "团队成员" : author)
                .append("</span><span>导出时间：").append(exportedAt).append("</span>");
        if (!tags.isEmpty()) {
            sb.append("<span>标签：").append(tags).append("</span>");
        }
        sb.append("</div></div><div class=\"body\">");

        int idx = 0;
        for (Map<String, Object> cell : cells) {
            idx++;
            String type = str(cell.get("type")).isEmpty() ? "SQL" : str(cell.get("type")).toUpperCase(Locale.ROOT);
            String cellTitle = escapeHtml(str(cell.get("title")).isEmpty() ? ("Cell #" + idx) : str(cell.get("title")));
            String content = escapeHtml(cell.get("content") != null ? String.valueOf(cell.get("content")) : "");

            sb.append("<section class=\"cell\"><div class=\"cell-head\"><span>")
                    .append(cellTitle).append("</span><span class=\"badge\">").append(escapeHtml(type)).append("</span></div>");

            if ("MARKDOWN".equals(type)) {
                sb.append("<div class=\"md-block\">").append(content).append("</div>");
            } else {
                if (!content.isEmpty()) {
                    sb.append("<pre>").append(content).append("</pre>");
                }
                Object snapObj = cell.get("snapshot") != null ? cell.get("snapshot") : cell.get("result");
                if (snapObj instanceof Map<?, ?> snap) {
                    List<String> cols = extractStringList(snap.get("columns"));
                    Object rawRowsObj = snap.get("rows");
                    if (!cols.isEmpty() && rawRowsObj instanceof List<?> rowList) {
                        sb.append("<table><thead><tr>");
                        for (String col : cols) {
                            sb.append("<th>").append(escapeHtml(col)).append("</th>");
                        }
                        sb.append("</tr></thead><tbody>");
                        int shown = 0;
                        for (Object rObj : rowList) {
                            if (shown++ >= 200) break;
                            if (rObj instanceof Map<?, ?> rm) {
                                sb.append("<tr>");
                                for (String col : cols) {
                                    Object val = rm.get(col);
                                    sb.append("<td>").append(escapeHtml(val == null ? "NULL" : String.valueOf(val))).append("</td>");
                                }
                                sb.append("</tr>");
                            }
                        }
                        sb.append("</tbody></table>");
                    }
                }
            }
            sb.append("</section>");
        }

        sb.append("</div><div class=\"footer\">稳骥 Pacer 企业级数据库协同分析离线报告（已执行动态数据脱敏）</div></div></body></html>");
        return sb.toString();
    }

    static List<UltimatePlatformService.ForeignKeyRelation> discoverVirtualForeignKeys(
            String currentTable,
            List<String> currentColumns,
            Map<String, List<String>> schemaTables,
            Set<String> existingPhysicalKeys) {
        if (currentTable == null || currentColumns == null || schemaTables == null) {
            return Collections.emptyList();
        }
        String currLower = currentTable.toLowerCase(Locale.ROOT);
        Set<String> existing = existingPhysicalKeys != null ? existingPhysicalKeys : Collections.emptySet();
        Map<String, String> tableNameByLower = new LinkedHashMap<>();
        for (String t : schemaTables.keySet()) {
            tableNameByLower.put(t.toLowerCase(Locale.ROOT), t);
        }

        List<UltimatePlatformService.ForeignKeyRelation> virtuals = new ArrayList<>();
        for (String col : currentColumns) {
            String cl = col.toLowerCase(Locale.ROOT);
            if (!cl.endsWith("_id") || cl.length() <= 3) continue;
            String stem = cl.substring(0, cl.length() - 3);
            List<String> candidates = List.of(
                    stem, stem + "s", stem + "es", "t_" + stem, "t_" + stem + "s", "sys_" + stem, "tb_" + stem);
            for (String cand : candidates) {
                String matchedTable = tableNameByLower.get(cand);
                if (matchedTable == null || matchedTable.equalsIgnoreCase(currentTable)) continue;
                List<String> targetCols = schemaTables.getOrDefault(matchedTable, Collections.emptyList());
                String pkCol = findColumnIgnoreCase(targetCols, "id");
                if (pkCol == null) continue;
                String dedupKey = "PARENT:" + cl + "->" + matchedTable.toLowerCase(Locale.ROOT) + "." + pkCol.toLowerCase(Locale.ROOT);
                if (!existing.contains(dedupKey)) {
                    virtuals.add(new UltimatePlatformService.ForeignKeyRelation(
                            "PARENT", "VIRTUAL_FK", "vfk_" + currLower + "_" + cl,
                            col, matchedTable, pkCol));
                }
                break;
            }
        }

        String currPk = findColumnIgnoreCase(currentColumns, "id");
        if (currPk != null) {
            Set<String> expectedChildCols = new LinkedHashSet<>();
            String stripped = stripTablePrefix(currLower);
            expectedChildCols.add(stripped + "_id");
            if (stripped.endsWith("ies") && stripped.length() > 3) {
                expectedChildCols.add(stripped.substring(0, stripped.length() - 3) + "y_id");
            } else if (stripped.endsWith("s") && stripped.length() > 2) {
                expectedChildCols.add(stripped.substring(0, stripped.length() - 1) + "_id");
            }
            expectedChildCols.add(currLower + "_id");

            for (Map.Entry<String, List<String>> entry : schemaTables.entrySet()) {
                String otherTable = entry.getKey();
                if (otherTable.equalsIgnoreCase(currentTable)) continue;
                for (String childCol : entry.getValue()) {
                    if (expectedChildCols.contains(childCol.toLowerCase(Locale.ROOT))) {
                        String dedupKey = "CHILD:" + currPk.toLowerCase(Locale.ROOT) + "->"
                                + otherTable.toLowerCase(Locale.ROOT) + "." + childCol.toLowerCase(Locale.ROOT);
                        if (!existing.contains(dedupKey)) {
                            virtuals.add(new UltimatePlatformService.ForeignKeyRelation(
                                    "CHILD", "VIRTUAL_FK", "vfk_" + otherTable.toLowerCase(Locale.ROOT) + "_" + childCol.toLowerCase(Locale.ROOT),
                                    currPk, otherTable, childCol));
                        }
                        break;
                    }
                }
            }
        }
        return virtuals;
    }

    // =========================================================================
    // 5. SQL 构造、图表序列、CSV/Markdown 格式化与视图映射工具
    // =========================================================================

    static String buildSelectWithLimit(SqlDialect dialect, String table, List<String> cols,
                                       String watermarkCol, String orderCol, int limit) {
        StringBuilder sb = new StringBuilder("SELECT ");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(dialect.quoteIdentifier(cols.get(i)));
        }
        sb.append(" FROM ").append(dialect.quoteIdentifier(table));
        if (watermarkCol != null && !watermarkCol.isBlank()) {
            sb.append(" WHERE ").append(dialect.quoteIdentifier(watermarkCol)).append(" > ?");
        }
        if (orderCol != null && !orderCol.isBlank()) {
            sb.append(" ORDER BY ").append(dialect.quoteIdentifier(orderCol)).append(" ASC");
        }
        if (dialect == SqlDialect.ORACLE) {
            sb.append(" FETCH FIRST ").append(limit).append(" ROWS ONLY");
        } else {
            sb.append(" LIMIT ").append(limit);
        }
        return sb.toString();
    }

    static String buildRelatedLookupSql(SqlDialect dialect, String table, String col, int limit) {
        String base = "SELECT * FROM " + dialect.quoteIdentifier(table)
                + " WHERE " + dialect.quoteIdentifier(col) + " = ?";
        return dialect == SqlDialect.ORACLE ? (base + " FETCH FIRST " + limit + " ROWS ONLY") : (base + " LIMIT " + limit);
    }

    static String buildInsertSql(SqlDialect dialect, String table, List<String> cols) {
        StringBuilder sb = new StringBuilder("INSERT INTO ").append(dialect.quoteIdentifier(table)).append(" (");
        StringBuilder qs = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) { sb.append(", "); qs.append(", "); }
            sb.append(dialect.quoteIdentifier(cols.get(i)));
            qs.append('?');
        }
        return sb.append(") VALUES (").append(qs).append(')').toString();
    }

    static String buildUpsertSql(SqlDialect dialect, String table, List<String> cols, List<String> pkCols) {
        String insert = buildInsertSql(dialect, table, cols);
        if (pkCols == null || pkCols.isEmpty()) return insert;
        Set<String> pkSet = new HashSet<>();
        for (String pk : pkCols) pkSet.add(pk.toLowerCase(Locale.ROOT));
        List<String> updateCols = new ArrayList<>();
        for (String c : cols) {
            if (!pkSet.contains(c.toLowerCase(Locale.ROOT))) updateCols.add(c);
        }
        if (updateCols.isEmpty()) return insert;
        if (dialect == SqlDialect.MYSQL) {
            StringBuilder sb = new StringBuilder(insert).append(" ON DUPLICATE KEY UPDATE ");
            for (int i = 0; i < updateCols.size(); i++) {
                if (i > 0) sb.append(", ");
                String qc = dialect.quoteIdentifier(updateCols.get(i));
                sb.append(qc).append(" = VALUES(").append(qc).append(')');
            }
            return sb.toString();
        }
        if (dialect == SqlDialect.POSTGRES) {
            StringBuilder sb = new StringBuilder(insert).append(" ON CONFLICT (");
            for (int i = 0; i < pkCols.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(dialect.quoteIdentifier(pkCols.get(i)));
            }
            sb.append(") DO UPDATE SET ");
            for (int i = 0; i < updateCols.size(); i++) {
                if (i > 0) sb.append(", ");
                String qc = dialect.quoteIdentifier(updateCols.get(i));
                sb.append(qc).append(" = EXCLUDED.").append(qc);
            }
            return sb.toString();
        }
        return insert;
    }

    static Map<String, Object> buildChartSeries(List<String> columns, List<Map<String, Object>> rows, String chartType) {
        Map<String, Object> chart = new LinkedHashMap<>();
        String normType = chartType == null ? "TABLE" : chartType.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("BAR", "LINE", "PIE", "TABLE").contains(normType)) normType = "TABLE";
        chart.put("chartType", normType);
        if (columns == null || columns.isEmpty() || rows == null || rows.isEmpty()) {
            chart.put("categories", Collections.emptyList());
            chart.put("series", Collections.emptyList());
            return chart;
        }
        String labelCol = columns.get(0);
        List<String> numericCols = new ArrayList<>();
        for (int c = 0; c < columns.size(); c++) {
            String col = columns.get(c);
            if (c == 0 && columns.size() > 1) continue;
            boolean looksNumeric = false;
            for (int r = 0; r < Math.min(10, rows.size()); r++) {
                Object v = rows.get(r).get(col);
                if (v != null && NUMBER_LITERAL_PATTERN.matcher(String.valueOf(v).trim()).matches()) {
                    looksNumeric = true;
                    break;
                }
            }
            if (looksNumeric) numericCols.add(col);
        }

        List<String> categories = new ArrayList<>();
        int cap = Math.min(50, rows.size());
        for (int r = 0; r < cap; r++) {
            Object lv = rows.get(r).get(labelCol);
            categories.add(lv == null ? "" : String.valueOf(lv));
        }

        List<Map<String, Object>> series = new ArrayList<>();
        for (String numCol : numericCols) {
            List<Double> values = new ArrayList<>(cap);
            for (int r = 0; r < cap; r++) {
                Object v = rows.get(r).get(numCol);
                double d = 0.0d;
                if (v != null) {
                    try { d = Double.parseDouble(String.valueOf(v).trim()); } catch (Exception ignored) {}
                }
                values.add(d);
            }
            series.add(Map.of("name", numCol, "data", values));
        }
        chart.put("labelColumn", labelCol);
        chart.put("categories", categories);
        chart.put("series", series);
        return chart;
    }

    static String renderReportMarkdown(String title, String dbName, List<String> columns,
                                       List<Map<String, Object>> rows, int maskedColCount, long durationMs) {
        StringBuilder md = new StringBuilder();
        md.append("### ").append(title).append("\n")
                .append("> **目标库**：`").append(dbName).append("`\n")
                .append("> **统计行数**：").append(rows.size()).append(" 行")
                .append("（脱敏字段 ").append(maskedColCount).append(" 个，耗时 ")
                .append(durationMs).append(" ms）\n\n");
        if (!columns.isEmpty() && !rows.isEmpty()) {
            md.append("| ").append(String.join(" | ", columns)).append(" |\n");
            md.append("| ").append(String.join(" | ", Collections.nCopies(columns.size(), "---"))).append(" |\n");
            int previewCount = Math.min(10, rows.size());
            for (int r = 0; r < previewCount; r++) {
                Map<String, Object> row = rows.get(r);
                List<String> vals = new ArrayList<>(columns.size());
                for (String col : columns) {
                    Object v = row.get(col);
                    vals.add(v == null ? "NULL" : String.valueOf(v).replace("|", "\\|").replace("\n", " "));
                }
                md.append("| ").append(String.join(" | ", vals)).append(" |\n");
            }
        }
        return md.toString();
    }

    static String renderCsv(List<String> columns, List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(csvEscape(columns.get(i)));
        }
        sb.append('\n');
        for (Map<String, Object> row : rows) {
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) sb.append(',');
                Object v = row.get(columns.get(i));
                sb.append(csvEscape(v == null ? "" : String.valueOf(v)));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    static String csvEscape(String val) {
        if (val == null) return "";
        String safe = val;
        if (safe.startsWith("=") || safe.startsWith("+") || safe.startsWith("-") || safe.startsWith("@")) {
            safe = "'" + safe;
        }
        if (safe.contains(",") || safe.contains("\"") || safe.contains("\n") || safe.contains("\r")) {
            return "\"" + safe.replace("\"", "\"\"") + "\"";
        }
        return safe;
    }

    static String buildChannelWebhookPayload(ObjectMapper mapper, String channel, String title, String markdown, long ts) throws Exception {
        return switch (channel) {
            case "FEISHU" -> mapper.writeValueAsString(Map.of(
                    "msg_type", "interactive",
                    "card", Map.of(
                            "header", Map.of("title", Map.of("tag", "plain_text", "content", title), "template", "blue"),
                            "elements", List.of(Map.of("tag", "markdown", "content", markdown))
                    )
            ));
            case "DINGTALK" -> mapper.writeValueAsString(Map.of(
                    "msgtype", "markdown",
                    "markdown", Map.of("title", title, "text", markdown)
            ));
            case "WECOM" -> mapper.writeValueAsString(Map.of(
                    "msgtype", "markdown",
                    "markdown", Map.of("content", markdown)
            ));
            default -> mapper.writeValueAsString(Map.of(
                    "event", "SCHEDULED_REPORT",
                    "title", title,
                    "content", markdown,
                    "timestamp", ts
            ));
        };
    }

    static int defaultPostJson(String targetUrl, String jsonPayload) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(5000);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        try (InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream()) {
            if (is != null) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[512];
                int n = is.read(buf);
                if (n > 0) bos.write(buf, 0, n);
            }
        } catch (Exception ignored) {
        } finally {
            conn.disconnect();
        }
        return code;
    }

    static String computeMaskedRowsDigest(List<String> cols, List<Map<String, Object>> rows) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(String.join("|", cols).getBytes(StandardCharsets.UTF_8));
            md.update((byte) '\n');
            for (Map<String, Object> row : rows) {
                for (int i = 0; i < cols.size(); i++) {
                    if (i > 0) md.update((byte) '|');
                    Object v = row.get(cols.get(i));
                    md.update((v == null ? "<NULL>" : String.valueOf(v)).getBytes(StandardCharsets.UTF_8));
                }
                md.update((byte) '\n');
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            return "";
        }
    }

    static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static List<String> extractStringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                String s = str(item);
                if (!s.isEmpty()) out.add(s);
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String tok : s.split("[,;]+")) {
                if (!tok.isBlank()) out.add(tok.trim());
            }
        }
        return out;
    }

    private static Object getRowValueIgnoreCase(Map<String, Object> row, String col) {
        if (row.containsKey(col)) return row.get(col);
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(col)) return e.getValue();
        }
        return null;
    }

    private static String findColumnIgnoreCase(List<String> cols, String target) {
        if (cols == null || target == null) return null;
        for (String c : cols) {
            if (c != null && c.equalsIgnoreCase(target)) return c;
        }
        return null;
    }

    private static String stripTablePrefix(String lowerTable) {
        for (String p : List.of("t_", "tb_", "sys_", "biz_")) {
            if (lowerTable.startsWith(p) && lowerTable.length() > p.length() + 1) {
                return lowerTable.substring(p.length());
            }
        }
        return lowerTable;
    }

    private static boolean isParamStartChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isParamPartChar(char c) {
        return isParamStartChar(c) || (c >= '0' && c <= '9');
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }
}
