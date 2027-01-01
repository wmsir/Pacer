package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.utils.InstanceExecConfig;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 大表无锁在线变更执行器（F5 / P7：集成 gh-ost 交互式 Socket/Flag 控制、ALGORITHM=INSTANT 可行性评估、
 * pt-online-schema-change 与 PostgreSQL pg_repack 命令构造）
 * <p>
 * 当实例开启 {@code execParams.onlineDdlTool = GH_OST | PT_OSC | PG_REPACK} 时，
 * 自动通过零 Shell 注入的 {@link ProcessBuilder} 调用对应在线 DDL / 重整工具完成无锁变更与动态节流控制。
 * </p>
 */
@Slf4j
@Service
public class OnlineDdlExecutorService {

    private static final Pattern ALTER_TABLE_PATTERN = Pattern.compile(
            "(?is)^\\s*ALTER\\s+TABLE\\s+(?:[`\"]?([a-zA-Z0-9_]+)[`\"]?\\.)?[`\"]?([a-zA-Z0-9_]+)[`\"]?\\s+(.+?)\\s*;?\\s*$");
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");
    private static final Pattern VERSION_PATTERN = Pattern.compile("(\\d+)\\.(\\d+)(?:\\.(\\d+))?");
    private static final Pattern ALLOWED_GHOST_COMMAND = Pattern.compile(
            "^(?:throttle|no-throttle|status|panic|unpostpone|chunk-size=[1-9]\\d{1,5}|max-lag-millis=[1-9]\\d{1,6})$");
    private static final int GHOST_SOCKET_TIMEOUT_MS = 1500;

    private final ConcurrentHashMap<Long, GhostControlOptions> activeTicketControls = new ConcurrentHashMap<>();

    @Value("${wmdb.online-ddl.ghost-bin:gh-ost}")
    private String ghostBin = "gh-ost";

    @Value("${wmdb.online-ddl.pt-osc-bin:pt-online-schema-change}")
    private String ptOscBin = "pt-online-schema-change";

    @Value("${wmdb.online-ddl.pg-repack-bin:pg_repack}")
    private String pgRepackBin = "pg_repack";

    @Value("${wmdb.online-ddl.max-lag-millis:1500}")
    private int maxLagMillis = 1500;

    @Value("${wmdb.online-ddl.chunk-size:1000}")
    private int chunkSize = 1000;

    public void registerTicketControl(Long ticketId, GhostControlOptions options) {
        if (ticketId != null && options != null) {
            activeTicketControls.put(ticketId, options);
        }
    }

    public GhostControlOptions getTicketControl(Long ticketId) {
        return ticketId != null ? activeTicketControls.get(ticketId) : null;
    }

    public void unregisterTicketControl(Long ticketId) {
        if (ticketId != null) {
            activeTicketControls.remove(ticketId);
        }
    }

    public String resolveToolForInstance(DbInstance instance) {
        if (instance == null) return "NONE";
        String dbType = instance.getDbType() != null ? instance.getDbType().trim().toLowerCase(Locale.ROOT) : "";
        InstanceExecConfig cfg = InstanceExecConfig.parse(instance);
        String tool = cfg.getOnlineDdlTool() != null ? cfg.getOnlineDdlTool().trim().toUpperCase(Locale.ROOT) : "NONE";
        if ("mysql".equals(dbType) || "mariadb".equals(dbType)) {
            if ("GH_OST".equals(tool) || "PT_OSC".equals(tool)) {
                return tool;
            }
            return "NONE";
        }
        if ("postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
            if ("PG_REPACK".equals(tool)) {
                return "PG_REPACK";
            }
            return "NONE";
        }
        return "NONE";
    }

    public static ParsedAlter parseAlterTable(String sql, String fallbackDb) {
        if (sql == null || sql.isBlank()) return null;
        String clean = SqlQueryService.stripLeadingComments(sql).trim();
        Matcher m = ALTER_TABLE_PATTERN.matcher(clean);
        if (!m.matches()) return null;
        String schema = m.group(1) != null && !m.group(1).isBlank() ? m.group(1).trim() : (fallbackDb != null ? fallbackDb.trim() : "");
        String table = m.group(2).trim();
        String alterSpec = m.group(3).trim();
        if (schema.isEmpty() || table.isEmpty() || alterSpec.isEmpty()) return null;
        return new ParsedAlter(schema, table, alterSpec);
    }

    /**
     * 静态评估 ALTER TABLE / DDL 语句在指定数据库引擎与版本上的 ALGORITHM=INSTANT / INPLACE / COPY 可行性。
     */
    public static Map<String, Object> analyzeInstantDdlFeasibility(String dbType, String dbVersion, String alterSql) {
        String normType = (dbType != null && !dbType.isBlank()) ? dbType.trim().toLowerCase(Locale.ROOT) : "mysql";
        String versionStr = dbVersion != null ? dbVersion.trim() : "";
        int[] ver = parseSemanticVersion(versionStr);
        String cleanSql = SqlQueryService.stripLeadingComments(alterSql != null ? alterSql : "").trim();
        if (cleanSql.isEmpty()) {
            throw new BusinessException("A0400", "待评估的 DDL 语句不能为空");
        }
        String noSemi = cleanSql.endsWith(";") ? cleanSql.substring(0, cleanSql.length() - 1).trim() : cleanSql;

        if ("postgresql".equals(normType) || "postgres".equals(normType)
                || "opengauss".equals(normType) || "kingbase".equals(normType)) {
            return analyzePostgresInstantDdl(normType, versionStr, ver, noSemi);
        }

        // MySQL / MariaDB / TiDB / OceanBase
        ParsedAlter parsed = parseAlterTable(noSemi, "__db__");
        if (parsed == null) {
            Map<String, Object> nonAlter = new LinkedHashMap<>();
            nonAlter.put("dbType", normType);
            nonAlter.put("dbVersion", versionStr);
            nonAlter.put("algorithm", "UNKNOWN");
            nonAlter.put("instantSupported", false);
            nonAlter.put("lockMode", "SHARED");
            nonAlter.put("requiresShadowTool", false);
            nonAlter.put("recommendedTool", "NATIVE_DDL");
            nonAlter.put("operations", List.of("NON_ALTER_DDL"));
            nonAlter.put("recommendedSql", cleanSql);
            nonAlter.put("reason", "当前语句不是标准 ALTER TABLE 语句，将按引擎默认在线能力执行");
            nonAlter.put("caveats", Collections.emptyList());
            return nonAlter;
        }

        boolean isMysql8012Plus = (ver[0] > 8) || (ver[0] == 8 && (ver[1] > 0 || ver[2] >= 12));
        boolean isMysql8029Plus = (ver[0] > 8) || (ver[0] == 8 && (ver[1] > 0 || ver[2] >= 29));
        boolean isMaria103Plus = versionStr.toLowerCase(Locale.ROOT).contains("mariadb")
                && (ver[0] > 10 || (ver[0] == 10 && ver[1] >= 3));
        boolean isTidbOrOb = "tidb".equals(normType) || "oceanbase".equals(normType);
        boolean versionKnown = ver[0] > 0;
        if (!versionKnown && !isTidbOrOb) {
            // 未显式指定版本时按 MySQL 8.0.29+ 保守提示并在 caveats 标注需核验实际版本
            isMysql8012Plus = true;
            isMysql8029Plus = true;
        }

        List<String> clauses = splitTopLevelAlterClauses(parsed.alterSpec());
        List<String> operations = new ArrayList<>();
        List<String> caveats = new ArrayList<>();
        if (!versionKnown && !isTidbOrOb) {
            caveats.add("未获取到数据库精确版本号，本次评估按 MySQL 8.0.29+ 能力测算；若实际低于 8.0.12 请切换无锁影子表工具");
        }

        // 严重度等级：0 = INSTANT, 1 = INPLACE, 2 = COPY
        int worstLevel = 0;
        String lockMode = "NONE";
        List<String> reasons = new ArrayList<>();

        for (String rawClause : clauses) {
            String clause = rawClause.trim();
            if (clause.isEmpty()) continue;
            String upper = clause.toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
            // 跳过显式 ALGORITHM= / LOCK= 选项子句
            if (upper.startsWith("ALGORITHM") || upper.startsWith("LOCK")) {
                continue;
            }

            if (upper.startsWith("ADD COLUMN") || (upper.startsWith("ADD ")
                    && !upper.startsWith("ADD INDEX") && !upper.startsWith("ADD KEY")
                    && !upper.startsWith("ADD UNIQUE") && !upper.startsWith("ADD FULLTEXT")
                    && !upper.startsWith("ADD SPATIAL") && !upper.startsWith("ADD PRIMARY")
                    && !upper.startsWith("ADD CONSTRAINT") && !upper.startsWith("ADD FOREIGN")
                    && !upper.startsWith("ADD PARTITION"))) {
                operations.add("ADD_COLUMN");
                boolean positional = upper.contains(" FIRST") || upper.contains(" AFTER ");
                boolean generatedStored = upper.contains("GENERATED ALWAYS") && upper.contains("STORED");
                boolean autoInc = upper.contains("AUTO_INCREMENT");
                if (generatedStored || autoInc) {
                    worstLevel = Math.max(worstLevel, 2);
                    lockMode = "SHARED";
                    reasons.add("新增 STORED 生成列或 AUTO_INCREMENT 自增列需重建表（COPY）");
                } else if (isTidbOrOb) {
                    reasons.add("分布式引擎新增列为元数据秒级变更（INSTANT）");
                } else if (positional) {
                    if (isMysql8029Plus) {
                        reasons.add("MySQL 8.0.29+ 支持任意位置（FIRST/AFTER）ADD COLUMN 使用 ALGORITHM=INSTANT");
                        caveats.add("INSTANT 变更受单表 64 次行版本上限（TOTAL_ROW_VERSIONS）约束，且不支持 ROW_FORMAT=COMPRESSED / FULLTEXT 表");
                    } else {
                        worstLevel = Math.max(worstLevel, 1);
                        reasons.add("MySQL 8.0.29 之前指定 FIRST/AFTER 位置新增列不支持 INSTANT，将降级为 INPLACE 重建表");
                    }
                } else if (isMysql8012Plus || isMaria103Plus) {
                    reasons.add("表尾新增列支持 ALGORITHM=INSTANT，毫秒级仅修改数据字典，不阻塞读写");
                    caveats.add("请确认表未启用 ROW_FORMAT=COMPRESSED、未包含 FULLTEXT 索引，且行版本计数未达 64 上限");
                } else {
                    worstLevel = Math.max(worstLevel, 1);
                    reasons.add("当前版本低于 MySQL 8.0.12，新增列不支持 INSTANT，需 INPLACE 重建或使用无锁影子表");
                }
            } else if (upper.startsWith("DROP COLUMN") || (upper.startsWith("DROP ")
                    && !upper.startsWith("DROP INDEX") && !upper.startsWith("DROP KEY")
                    && !upper.startsWith("DROP PRIMARY") && !upper.startsWith("DROP FOREIGN")
                    && !upper.startsWith("DROP CONSTRAINT") && !upper.startsWith("DROP PARTITION"))) {
                operations.add("DROP_COLUMN");
                if (isTidbOrOb || isMysql8029Plus) {
                    reasons.add("MySQL 8.0.29+ 支持 DROP COLUMN 使用 ALGORITHM=INSTANT（逻辑移除元数据，空间随后续页合并回收）");
                    caveats.add("若被删除列被索引引用，需先删除对应索引方可使用 INSTANT");
                } else {
                    worstLevel = Math.max(worstLevel, 1);
                    reasons.add("当前版本低于 MySQL 8.0.29，删除列不支持 INSTANT，需重建聚簇表（建议使用无锁影子表）");
                }
            } else if (upper.startsWith("RENAME COLUMN")) {
                operations.add("RENAME_COLUMN");
                if (isTidbOrOb || isMysql8012Plus) {
                    reasons.add("RENAME COLUMN 仅修改元数据字典，支持 ALGORITHM=INSTANT");
                } else {
                    worstLevel = Math.max(worstLevel, 1);
                    reasons.add("低版本重命名列需 INPLACE 处理");
                }
            } else if (upper.contains("SET DEFAULT") || upper.contains("DROP DEFAULT")) {
                operations.add("ALTER_DEFAULT");
                if (isTidbOrOb || isMysql8012Plus) {
                    reasons.add("修改或移除列默认值仅更新元数据，支持 ALGORITHM=INSTANT");
                } else {
                    worstLevel = Math.max(worstLevel, 1);
                }
            } else if (upper.startsWith("ADD INDEX") || upper.startsWith("ADD KEY")
                    || upper.startsWith("ADD UNIQUE") || upper.startsWith("DROP INDEX")
                    || upper.startsWith("DROP KEY") || upper.startsWith("RENAME INDEX")
                    || upper.startsWith("RENAME KEY")) {
                operations.add("INDEX_DDL");
                worstLevel = Math.max(worstLevel, 1);
                reasons.add("二级索引增删/重命名支持 ALGORITHM=INPLACE, LOCK=NONE，无需表拷贝");
            } else if (upper.startsWith("MODIFY ") || upper.startsWith("CHANGE ")) {
                operations.add("MODIFY_COLUMN");
                worstLevel = Math.max(worstLevel, 2);
                lockMode = "SHARED";
                reasons.add("MODIFY/CHANGE COLUMN 变更数据类型、可空性或缩窄长度通常需要 ALGORITHM=COPY 锁表重建，大表强烈建议使用 gh-ost / pt-osc 无锁变更");
            } else if (upper.contains("CONVERT TO CHARACTER SET") || upper.startsWith("ADD PRIMARY")
                    || upper.startsWith("DROP PRIMARY") || upper.startsWith("FORCE")
                    || upper.startsWith("ENGINE")) {
                operations.add("TABLE_REBUILD_DDL");
                worstLevel = Math.max(worstLevel, 2);
                lockMode = "SHARED";
                reasons.add("字符集转换、主键重构或存储引擎重建属于高风险重型表重构（COPY），大表必须走无锁影子表");
            } else if (upper.startsWith("COMMENT")) {
                operations.add("TABLE_COMMENT");
                reasons.add("仅修改表注释支持元数据级快速生效");
            } else {
                operations.add("GENERAL_ALTER");
                worstLevel = Math.max(worstLevel, 1);
                reasons.add("该子句按 INPLACE 在线 DDL 评估，大表变更建议先检查主从延迟与磁盘余量");
            }
        }

        String algorithm = switch (worstLevel) {
            case 0 -> "INSTANT";
            case 1 -> "INPLACE";
            default -> "COPY";
        };
        boolean instantSupported = worstLevel == 0;
        boolean requiresShadowTool = worstLevel == 2;
        String recommendedTool = instantSupported ? "NATIVE_INSTANT_DDL"
                : (worstLevel == 1 ? "NATIVE_INPLACE_DDL" : "GH_OST");

        String recommendedSql = noSemi;
        String upperSql = noSemi.toUpperCase(Locale.ROOT);
        if (!upperSql.contains("ALGORITHM=") && !upperSql.contains("ALGORITHM =")) {
            if (instantSupported && !isTidbOrOb) {
                recommendedSql = noSemi + ", ALGORITHM=INSTANT;";
            } else if (worstLevel == 1 && !isTidbOrOb) {
                recommendedSql = noSemi + ", ALGORITHM=INPLACE, LOCK=NONE;";
            } else {
                recommendedSql = noSemi + ";";
            }
        } else {
            recommendedSql = noSemi + ";";
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dbType", normType);
        out.put("dbVersion", versionStr.isEmpty() ? "8.0+" : versionStr);
        out.put("algorithm", algorithm);
        out.put("instantSupported", instantSupported);
        out.put("lockMode", lockMode);
        out.put("requiresShadowTool", requiresShadowTool);
        out.put("recommendedTool", recommendedTool);
        out.put("operations", operations.isEmpty() ? List.of("ALTER_TABLE") : operations);
        out.put("recommendedSql", recommendedSql);
        out.put("reason", reasons.isEmpty() ? "已完成 DDL 算法可行性评估" : String.join("；", new LinkedHashSet<>(reasons)));
        out.put("caveats", caveats);
        return out;
    }

    private static Map<String, Object> analyzePostgresInstantDdl(String normType, String versionStr, int[] ver, String noSemi) {
        String upper = noSemi.toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
        boolean pg11Plus = ver[0] == 0 || ver[0] >= 11;
        String algorithm;
        boolean instantSupported;
        String lockMode;
        boolean requiresShadowTool;
        String recommendedTool;
        String reason;
        List<String> operations = new ArrayList<>();
        List<String> caveats = new ArrayList<>();
        String recommendedSql = noSemi + ";";

        if (upper.contains("ALTER COLUMN") && upper.contains(" TYPE ")) {
            operations.add("ALTER_COLUMN_TYPE");
            algorithm = "COPY";
            instantSupported = false;
            lockMode = "EXCLUSIVE";
            requiresShadowTool = true;
            recommendedTool = "PG_REPACK";
            reason = "修改列数据类型通常触发全表重写并持有 ACCESS EXCLUSIVE 排他锁，大表建议采用影子列双写或 pg_repack 在线重整";
        } else if (upper.startsWith("CREATE INDEX") && !upper.contains("CONCURRENTLY")) {
            operations.add("CREATE_INDEX");
            algorithm = "INPLACE";
            instantSupported = false;
            lockMode = "SHARED";
            requiresShadowTool = false;
            recommendedTool = "NATIVE_CONCURRENT_INDEX";
            recommendedSql = noSemi.replaceFirst("(?i)^CREATE\\s+(UNIQUE\\s+)?INDEX\\b", "CREATE $1INDEX CONCURRENTLY") + ";";
            reason = "普通 CREATE INDEX 会阻塞写入，建议改写为 CREATE INDEX CONCURRENTLY 实现零写阻塞建索引";
        } else if (upper.contains("ADD COLUMN") || (upper.contains("ALTER TABLE") && upper.contains(" ADD ") && !upper.contains("ADD CONSTRAINT"))) {
            operations.add("ADD_COLUMN");
            boolean volatileDefault = upper.contains("RANDOM()") || upper.contains("CLOCK_TIMESTAMP()") || upper.contains("UUID_GENERATE");
            if (pg11Plus && !volatileDefault) {
                algorithm = "INSTANT";
                instantSupported = true;
                lockMode = "NONE";
                requiresShadowTool = false;
                recommendedTool = "NATIVE_INSTANT_DDL";
                reason = "PostgreSQL 11+ 新增列（含常量默认值）为纯元数据 O(1) 秒级变更，无需重写全表";
                caveats.add("申请短暂 ACCESS EXCLUSIVE 元数据锁时建议配置 lock_timeout 防止长事务排队阻塞");
            } else {
                algorithm = "COPY";
                instantSupported = false;
                lockMode = "EXCLUSIVE";
                requiresShadowTool = true;
                recommendedTool = "PG_REPACK";
                reason = "包含易变默认值或低于 PostgreSQL 11 版本的带默认值加列会触发全表重写";
            }
        } else if (upper.contains("DROP COLUMN")) {
            operations.add("DROP_COLUMN");
            algorithm = "INSTANT";
            instantSupported = true;
            lockMode = "NONE";
            requiresShadowTool = false;
            recommendedTool = "NATIVE_INSTANT_DDL";
            reason = "DROP COLUMN 为元数据逻辑隐藏操作，瞬时完成；后续可通过 pg_repack 无锁回收物理膨胀空间";
        } else if (upper.startsWith("VACUUM FULL") || upper.startsWith("CLUSTER")) {
            operations.add("TABLE_REPACK");
            algorithm = "COPY";
            instantSupported = false;
            lockMode = "EXCLUSIVE";
            requiresShadowTool = true;
            recommendedTool = "PG_REPACK";
            reason = "VACUUM FULL / CLUSTER 会全程锁表阻塞业务读写，生产大表强烈建议使用 pg_repack 在线无锁重整";
        } else {
            operations.add("GENERAL_ALTER");
            algorithm = "INPLACE";
            instantSupported = false;
            lockMode = "SHARED";
            requiresShadowTool = false;
            recommendedTool = "NATIVE_DDL";
            reason = "建议设置 lock_timeout 并在业务低峰期执行该 DDL";
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dbType", normType);
        out.put("dbVersion", versionStr.isEmpty() ? "14+" : versionStr);
        out.put("algorithm", algorithm);
        out.put("instantSupported", instantSupported);
        out.put("lockMode", lockMode);
        out.put("requiresShadowTool", requiresShadowTool);
        out.put("recommendedTool", recommendedTool);
        out.put("operations", operations);
        out.put("recommendedSql", recommendedSql);
        out.put("reason", reason);
        out.put("caveats", caveats);
        return out;
    }

    private static int[] parseSemanticVersion(String versionStr) {
        if (versionStr == null || versionStr.isBlank()) {
            return new int[]{0, 0, 0};
        }
        Matcher m = VERSION_PATTERN.matcher(versionStr);
        if (!m.find()) {
            return new int[]{0, 0, 0};
        }
        int major = Integer.parseInt(m.group(1));
        int minor = Integer.parseInt(m.group(2));
        int patch = m.group(3) != null ? Integer.parseInt(m.group(3)) : 0;
        return new int[]{major, minor, patch};
    }

    private static List<String> splitTopLevelAlterClauses(String spec) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < spec.length(); i++) {
            char c = spec.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (!inSingle && !inDouble) {
                if (c == '(') depth++;
                else if (c == ')' && depth > 0) depth--;
                else if (c == ',' && depth == 0) {
                    parts.add(cur.toString().trim());
                    cur.setLength(0);
                    continue;
                }
            }
            cur.append(c);
        }
        if (cur.length() > 0) {
            parts.add(cur.toString().trim());
        }
        return parts;
    }

    public List<String> buildCommand(String tool, DbInstance instance, String password,
                                     ParsedAlter parsed, Path defaultsFile) {
        return buildCommand(tool, instance, password, parsed, defaultsFile, null);
    }

    public List<String> buildCommand(String tool, DbInstance instance, String password,
                                     ParsedAlter parsed, Path defaultsFile,
                                     GhostControlOptions controlOptions) {
        String host = instance.getHost() != null && !instance.getHost().isBlank() ? instance.getHost().trim() : "127.0.0.1";
        int port = instance.getPort() != null && instance.getPort() > 0 ? instance.getPort() : 3306;
        String user = instance.getUsername() != null ? instance.getUsername().trim() : "root";

        int effectiveChunk = (controlOptions != null && controlOptions.getChunkSizeOverride() != null && controlOptions.getChunkSizeOverride() > 0)
                ? controlOptions.getChunkSizeOverride() : chunkSize;
        int effectiveMaxLagMs = (controlOptions != null && controlOptions.getMaxLagMillisOverride() != null && controlOptions.getMaxLagMillisOverride() > 0)
                ? controlOptions.getMaxLagMillisOverride() : maxLagMillis;

        if ("GH_OST".equalsIgnoreCase(tool)) {
            List<String> cmd = new ArrayList<>();
            cmd.add(ghostBin);
            cmd.add("--host=" + host);
            cmd.add("--port=" + port);
            cmd.add("--user=" + user);
            if (defaultsFile != null) {
                cmd.add("--conf=" + defaultsFile.toAbsolutePath());
            } else {
                cmd.add("--password=" + (password != null ? password : ""));
            }
            cmd.add("--database=" + parsed.database());
            cmd.add("--table=" + parsed.table());
            cmd.add("--alter=" + parsed.alterSpec());
            cmd.add("--chunk-size=" + effectiveChunk);
            cmd.add("--max-lag-millis=" + effectiveMaxLagMs);
            if (controlOptions != null) {
                if (controlOptions.getServeSocketFile() != null && !controlOptions.getServeSocketFile().isBlank()) {
                    cmd.add("--serve-socket-file=" + controlOptions.getServeSocketFile().trim());
                }
                if (controlOptions.getServeTcpPort() != null && controlOptions.getServeTcpPort() > 0) {
                    cmd.add("--serve-tcp-port=" + controlOptions.getServeTcpPort());
                }
                if (controlOptions.getPostponeCutOverFlagFile() != null && !controlOptions.getPostponeCutOverFlagFile().isBlank()) {
                    cmd.add("--postpone-cut-over-flag-file=" + controlOptions.getPostponeCutOverFlagFile().trim());
                }
                if (controlOptions.getThrottleFlagFile() != null && !controlOptions.getThrottleFlagFile().isBlank()) {
                    cmd.add("--throttle-flag-file=" + controlOptions.getThrottleFlagFile().trim());
                }
            }
            cmd.add("--allow-on-master");
            cmd.add("--initially-drop-old-table");
            cmd.add("--initially-drop-ghost-table");
            cmd.add("--execute");
            return cmd;
        }

        if ("PG_REPACK".equalsIgnoreCase(tool)) {
            return buildPgRepackCommand(instance, parsed.database(), "public", parsed.table(), false, false, 60);
        }

        // pt-online-schema-change
        List<String> cmd = new ArrayList<>();
        cmd.add(ptOscBin);
        if (defaultsFile != null) {
            cmd.add("--defaults-file=" + defaultsFile.toAbsolutePath());
        }
        cmd.add("--alter=" + parsed.alterSpec());
        cmd.add("--chunk-size=" + effectiveChunk);
        cmd.add("--max-lag=" + Math.max(1, effectiveMaxLagMs / 1000));
        cmd.add("--execute");
        cmd.add("h=" + host + ",P=" + port + ",u=" + user + ",D=" + parsed.database() + ",t=" + parsed.table());
        return cmd;
    }

    /**
     * 构造零 Shell 注入的 PostgreSQL {@code pg_repack} 无锁在线表/索引重整命令（密码通过 PGPASSFILE / 环境变量传递，绝不出现在 CLI 参数中）。
     */
    public List<String> buildPgRepackCommand(DbInstance instance,
                                             String dbName,
                                             String schemaName,
                                             String tableName,
                                             boolean onlyIndexes,
                                             boolean noOrder,
                                             int waitTimeoutSec) {
        if (instance == null) {
            throw new BusinessException("A0400", "目标数据库实例不能为空");
        }
        String safeDb = validateSafeIdent(dbName != null && !dbName.isBlank() ? dbName : instance.getDatabaseName(), "数据库名");
        String safeSchema = (schemaName != null && !schemaName.isBlank()) ? validateSafeIdent(schemaName, "模式名") : "public";
        String safeTable = validateSafeIdent(tableName, "表名");
        String host = instance.getHost() != null && !instance.getHost().isBlank() ? instance.getHost().trim() : "127.0.0.1";
        int port = instance.getPort() != null && instance.getPort() > 0 ? instance.getPort() : 5432;
        String user = instance.getUsername() != null && !instance.getUsername().isBlank() ? instance.getUsername().trim() : "postgres";
        int safeWait = Math.max(5, Math.min(waitTimeoutSec > 0 ? waitTimeoutSec : 60, 3600));

        List<String> cmd = new ArrayList<>();
        cmd.add(pgRepackBin);
        cmd.add("-h");
        cmd.add(host);
        cmd.add("-p");
        cmd.add(String.valueOf(port));
        cmd.add("-U");
        cmd.add(user);
        cmd.add("-d");
        cmd.add(safeDb);
        cmd.add("--no-superuser-check");
        cmd.add("--wait-timeout=" + safeWait);
        cmd.add("-t");
        cmd.add(safeSchema + "." + safeTable);
        if (onlyIndexes) {
            cmd.add("--only-indexes");
        }
        if (noOrder) {
            cmd.add("--no-order");
        }
        return cmd;
    }

    /**
     * 向正在运行的 gh-ost 实例实时下发交互式控制指令（TCP Socket / Unix Domain Socket / Flag 文件双保险）。
     */
    public GhostDispatchResult dispatchGhostCommand(GhostControlOptions opts, String rawCommand) {
        String command = rawCommand != null ? rawCommand.trim() : "";
        if (!ALLOWED_GHOST_COMMAND.matcher(command).matches()) {
            throw new BusinessException("A0400", "非法的在线 DDL 控制指令：" + command);
        }
        if (opts == null) {
            return GhostDispatchResult.builder()
                    .dispatched(false)
                    .transport("STATE_RECORDED")
                    .command(command)
                    .message("未绑定实时 gh-ost 控制通道，控制状态已持久化等待执行器读取")
                    .build();
        }

        boolean flagUpdated = false;
        // 1. 维护 Flag 文件（throttle / no-throttle / unpostpone）
        try {
            if ("throttle".equals(command) && opts.getThrottleFlagFile() != null && !opts.getThrottleFlagFile().isBlank()) {
                Path tf = Paths.get(opts.getThrottleFlagFile().trim());
                if (tf.getParent() != null) Files.createDirectories(tf.getParent());
                Files.writeString(tf, "throttled\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                flagUpdated = true;
            } else if ("no-throttle".equals(command) && opts.getThrottleFlagFile() != null && !opts.getThrottleFlagFile().isBlank()) {
                Path tf = Paths.get(opts.getThrottleFlagFile().trim());
                Files.deleteIfExists(tf);
                flagUpdated = true;
            } else if ("unpostpone".equals(command) && opts.getPostponeCutOverFlagFile() != null && !opts.getPostponeCutOverFlagFile().isBlank()) {
                Path pf = Paths.get(opts.getPostponeCutOverFlagFile().trim());
                flagUpdated = Files.deleteIfExists(pf);
            }
        } catch (Exception ex) {
            log.warn("更新 gh-ost 控制标记文件失败 ({}): {}", command, ex.getMessage());
        }

        // 2. 优先尝试 TCP loopback 交互端口（--serve-tcp-port）
        if (opts.getServeTcpPort() != null && opts.getServeTcpPort() > 0) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", opts.getServeTcpPort()), GHOST_SOCKET_TIMEOUT_MS);
                socket.setSoTimeout(GHOST_SOCKET_TIMEOUT_MS);
                BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                bw.write(command);
                bw.write("\n");
                bw.flush();
                socket.shutdownOutput();
                BufferedReader br = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder reply = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null && reply.length() < 1024) {
                    if (reply.length() > 0) reply.append('\n');
                    reply.append(line);
                }
                return GhostDispatchResult.builder()
                        .dispatched(true)
                        .transport("TCP_SOCKET")
                        .command(command)
                        .reply(reply.toString())
                        .flagFileUpdated(flagUpdated)
                        .message("已通过 gh-ost TCP 控制端口下发指令：" + command)
                        .build();
            } catch (Exception ex) {
                log.debug("gh-ost TCP 控制端口 {} 不可达，尝试降级: {}", opts.getServeTcpPort(), ex.getMessage());
            }
        }

        // 3. 尝试 Unix Domain Socket（--serve-socket-file）
        if (opts.getServeSocketFile() != null && !opts.getServeSocketFile().isBlank()) {
            Path sockPath = Paths.get(opts.getServeSocketFile().trim());
            if (Files.exists(sockPath)) {
                try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                    channel.connect(UnixDomainSocketAddress.of(sockPath));
                    ByteBuffer outBuf = ByteBuffer.wrap((command + "\n").getBytes(StandardCharsets.UTF_8));
                    while (outBuf.hasRemaining()) {
                        channel.write(outBuf);
                    }
                    channel.shutdownOutput();
                    ByteBuffer inBuf = ByteBuffer.allocate(1024);
                    int read = channel.read(inBuf);
                    String reply = read > 0 ? new String(inBuf.array(), 0, read, StandardCharsets.UTF_8).trim() : "";
                    return GhostDispatchResult.builder()
                            .dispatched(true)
                            .transport("UNIX_SOCKET")
                            .command(command)
                            .reply(reply)
                            .flagFileUpdated(flagUpdated)
                            .message("已通过 gh-ost Unix Socket 下发指令：" + command)
                            .build();
                } catch (Exception ex) {
                    log.debug("gh-ost Unix Socket {} 不可达: {}", sockPath, ex.getMessage());
                }
            }
        }

        if (flagUpdated) {
            return GhostDispatchResult.builder()
                    .dispatched(true)
                    .transport("FLAG_FILE")
                    .command(command)
                    .flagFileUpdated(true)
                    .message("已通过控制标记文件生效指令：" + command)
                    .build();
        }

        return GhostDispatchResult.builder()
                .dispatched(false)
                .transport("STATE_RECORDED")
                .command(command)
                .flagFileUpdated(false)
                .message("实时控制端口未监听，指令已记录至控制状态表")
                .build();
    }

    /**
     * 审批放行 Cut-Over：删除 {@code --postpone-cut-over-flag-file} 并向实时 Socket 下发 {@code unpostpone}。
     */
    public GhostDispatchResult releasePostponeCutoverFlag(GhostControlOptions opts) {
        return dispatchGhostCommand(opts, "unpostpone");
    }

    public OnlineDdlResult executeOnlineAlter(String tool, DbInstance instance, String password,
                                              String dbName, String sql, int timeoutSec,
                                              BooleanSupplier isCancelled) {
        return executeOnlineAlter(tool, instance, password, dbName, sql, timeoutSec, isCancelled, null, null);
    }

    public OnlineDdlResult executeOnlineAlter(String tool, DbInstance instance, String password,
                                              String dbName, String sql, int timeoutSec,
                                              BooleanSupplier isCancelled,
                                              Long ticketId,
                                              GhostControlOptions suppliedControlOptions) {
        ParsedAlter parsed = parseAlterTable(sql, dbName);
        if (parsed == null) {
            return OnlineDdlResult.builder().applicable(false).build();
        }
        Path credFile = null;
        GhostControlOptions activeOpts = suppliedControlOptions;
        try {
            // 将密码写入权限受限的临时凭据文件，避免通过命令行参数暴露给 ps aux
            credFile = Files.createTempFile("pacer-ddl-", ".cnf");
            String cnf = "[client]\nuser=" + (instance.getUsername() != null ? instance.getUsername().trim() : "root")
                    + "\npassword=" + (password != null ? password : "") + "\n";
            Files.writeString(credFile, cnf, StandardCharsets.UTF_8);

            if (activeOpts != null && ticketId != null) {
                if (activeOpts.getPostponeCutOverFlagFile() != null && !activeOpts.getPostponeCutOverFlagFile().isBlank()) {
                    Path pf = Paths.get(activeOpts.getPostponeCutOverFlagFile().trim());
                    if (pf.getParent() != null) Files.createDirectories(pf.getParent());
                    if (!Files.exists(pf)) {
                        Files.writeString(pf, "postpone-cutover\n", StandardCharsets.UTF_8);
                    }
                }
                registerTicketControl(ticketId, activeOpts);
            }

            List<String> cmd = buildCommand(tool, instance, password, parsed, credFile, activeOpts);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            StringBuilder output = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (output.length() < 8192) {
                            output.append(line).append('\n');
                        }
                    }
                } catch (Exception ignored) {
                }
            }, "pacer-online-ddl-reader");
            reader.setDaemon(true);
            reader.start();

            long deadline = timeoutSec > 0 ? System.currentTimeMillis() + timeoutSec * 1000L : Long.MAX_VALUE;
            while (proc.isAlive()) {
                if (isCancelled != null && isCancelled.getAsBoolean()) {
                    proc.destroyForcibly();
                    return OnlineDdlResult.builder()
                            .applicable(true).success(false).cancelled(true)
                            .toolUsed(tool)
                            .message("在线无锁 DDL 工具 (" + tool + ") 执行已被实时取消")
                            .outputTail(output.toString())
                            .build();
                }
                if (System.currentTimeMillis() > deadline) {
                    proc.destroyForcibly();
                    return OnlineDdlResult.builder()
                            .applicable(true).success(false)
                            .toolUsed(tool)
                            .message("在线无锁 DDL 工具 (" + tool + ") 执行超过 " + timeoutSec + " 秒超时中断")
                            .outputTail(output.toString())
                            .build();
                }
                proc.waitFor(250, TimeUnit.MILLISECONDS);
            }
            reader.join(2000);
            int exit = proc.exitValue();
            return OnlineDdlResult.builder()
                    .applicable(true)
                    .success(exit == 0)
                    .toolUsed(tool)
                    .message(exit == 0 ? (tool + " 无锁变更完成") : (tool + " 执行失败 (exit=" + exit + "): " + tail(output.toString(), 400)))
                    .outputTail(output.toString())
                    .build();
        } catch (Exception e) {
            return OnlineDdlResult.builder()
                    .applicable(true)
                    .success(false)
                    .toolUsed(tool)
                    .message("无法启动在线无锁变更工具 " + tool + "（请确认运行环境已安装 " + ("GH_OST".equalsIgnoreCase(tool) ? ghostBin : ptOscBin) + "）：" + e.getMessage())
                    .build();
        } finally {
            if (ticketId != null) {
                unregisterTicketControl(ticketId);
            }
            if (credFile != null) {
                try {
                    Files.deleteIfExists(credFile);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String validateSafeIdent(String raw, String label) {
        if (raw == null || raw.trim().isEmpty() || !SAFE_IDENTIFIER.matcher(raw.trim()).matches()) {
            throw new BusinessException("A0400", "非法的" + label + "标识符：" + raw);
        }
        return raw.trim();
    }

    private static String tail(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(t.length() - max);
    }

    public record ParsedAlter(String database, String table, String alterSpec) {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GhostControlOptions {
        private String serveSocketFile;
        private Integer serveTcpPort;
        private String postponeCutOverFlagFile;
        private String throttleFlagFile;
        private Integer chunkSizeOverride;
        private Integer maxLagMillisOverride;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GhostDispatchResult {
        private boolean dispatched;
        private String transport;
        private String command;
        private String reply;
        private boolean flagFileUpdated;
        private String message;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OnlineDdlResult {
        private boolean applicable;
        private boolean success;
        private boolean cancelled;
        private String toolUsed;
        private String message;
        private String outputTail;
    }
}
