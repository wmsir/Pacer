package com.wmdb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.model.DbInstanceTestResultDTO;
import com.wmdb.model.SqlQueryResult;
import com.wmdb.security.JdbcUrlSecurityValidator;
import io.lettuce.core.KeyScanCursor;
import io.lettuce.core.KeyValue;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScoredValue;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ClickHouse / MongoDB / Redis 安全只读查询与连接探活服务（F17）
 * <p>
 * 强制白名单拦截一切写入或管理指令（如 ClickHouse INSERT/DROP、Redis SET/DEL/FLUSH/EVAL、
 * MongoDB insert/update/delete/$out/$merge），仅开放受控只读检索。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NoSqlReadOnlyQueryService {

    public static final Set<String> REDIS_READ_ONLY_COMMANDS = Set.of(
            "GET", "MGET", "HGET", "HGETALL", "HKEYS", "HLEN",
            "LRANGE", "LLEN", "SMEMBERS", "SCARD",
            "ZRANGE", "ZREVRANGE", "ZCARD", "ZSCORE",
            "TTL", "PTTL", "TYPE", "EXISTS", "DBSIZE", "INFO", "SCAN", "KEYS", "PING"
    );

    private static final Set<String> CLICKHOUSE_ALLOWED_PREFIXES = Set.of(
            "SELECT", "WITH", "SHOW", "DESCRIBE", "DESC", "EXPLAIN"
    );

    private static final Pattern TOKEN_PATTERN = Pattern.compile("\"([^\"]*)\"|'([^']*)'|(\\S+)");

    private final ObjectMapper objectMapper;

    public static boolean isCustomQueryEngine(String dbType) {
        if (dbType == null) return false;
        String t = dbType.trim().toLowerCase(Locale.ROOT);
        return "clickhouse".equals(t) || "mongodb".equals(t) || "redis".equals(t);
    }

    public SqlQueryResult executeReadOnly(DbInstance instance, String dbName, String queryText,
                                          String password, int timeoutSec, int maxRows) {
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        return switch (dbType) {
            case "clickhouse" -> executeClickHouse(instance, dbName, queryText, password, timeoutSec, maxRows);
            case "redis" -> executeRedis(instance, dbName, queryText, password, timeoutSec, maxRows);
            case "mongodb" -> executeMongo(instance, dbName, queryText, password, timeoutSec, maxRows);
            default -> throw new BusinessException("A0400", "不支持的非 JDBC 只读查询引擎：" + dbType);
        };
    }

    public DbInstanceTestResultDTO testConnection(String dbType, String url, String username, String password) {
        long start = System.currentTimeMillis();
        String safeType = JdbcUrlSecurityValidator.validateDbType(dbType);
        String safeUrl = JdbcUrlSecurityValidator.sanitizeJdbcUrl(safeType, url);
        try {
            if ("clickhouse".equals(safeType)) {
                String httpBase = normalizeClickHouseBaseUrl(safeUrl);
                HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
                HttpRequest.Builder rb = HttpRequest.newBuilder()
                        .uri(URI.create(httpBase + (httpBase.contains("?") ? "&" : "?") + "query=" + URLEncoder.encode("SELECT version()", StandardCharsets.UTF_8)))
                        .timeout(Duration.ofSeconds(5))
                        .GET();
                if (username != null && !username.isBlank()) {
                    rb.header("X-ClickHouse-User", username.trim());
                }
                if (password != null && !password.isEmpty()) {
                    rb.header("X-ClickHouse-Key", password);
                }
                HttpResponse<String> resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                long cost = System.currentTimeMillis() - start;
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    return DbInstanceTestResultDTO.builder()
                            .success(true).latencyMs(cost)
                            .databaseProductName("ClickHouse")
                            .databaseProductVersion(resp.body().trim())
                            .driverName("ClickHouse HTTP Read-Only Client")
                            .message("ClickHouse 连通性测试成功！响应耗时: " + cost + "ms")
                            .build();
                }
                return DbInstanceTestResultDTO.builder()
                        .success(false).latencyMs(cost)
                        .errorMessage("ClickHouse HTTP 返回状态码 " + resp.statusCode())
                        .message("ClickHouse 连接失败（HTTP " + resp.statusCode() + "）")
                        .build();
            } else if ("redis".equals(safeType)) {
                RedisURI uri = buildRedisUri(safeUrl, username, password, 4, null);
                RedisClient client = RedisClient.create(uri);
                try (StatefulRedisConnection<String, String> conn = client.connect()) {
                    String pong = conn.sync().ping();
                    long cost = System.currentTimeMillis() - start;
                    return DbInstanceTestResultDTO.builder()
                            .success(true).latencyMs(cost)
                            .databaseProductName("Redis")
                            .databaseProductVersion(pong)
                            .driverName("Lettuce Redis Read-Only Client")
                            .message("Redis 连通性测试成功（" + pong + "）！响应耗时: " + cost + "ms")
                            .build();
                } finally {
                    client.shutdown();
                }
            } else if ("mongodb".equals(safeType)) {
                try (MongoClient client = createMongoClient(safeUrl, username, password, 4)) {
                    Document res = client.getDatabase("admin").runCommand(new Document("ping", 1));
                    long cost = System.currentTimeMillis() - start;
                    return DbInstanceTestResultDTO.builder()
                            .success(true).latencyMs(cost)
                            .databaseProductName("MongoDB")
                            .databaseProductVersion("ok=" + res.get("ok"))
                            .driverName("MongoDB Sync Read-Only Driver")
                            .message("MongoDB 连通性测试成功！响应耗时: " + cost + "ms")
                            .build();
                }
            }
            throw new BusinessException("A0400", "不支持的连接测试引擎：" + safeType);
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - start;
            return DbInstanceTestResultDTO.builder()
                    .success(false).latencyMs(cost)
                    .errorMessage(safeType.toUpperCase(Locale.ROOT) + " 连接失败：" + e.getMessage())
                    .message("连接失败，请核对主机、端口、账号密码与网络可达性")
                    .build();
        }
    }

    // ------------------------------------------------------------------ ClickHouse

    public static void validateClickHouseReadOnlySql(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new BusinessException("A0400", "ClickHouse 查询语句不能为空");
        }
        String trimmed = SqlQueryService.stripLeadingComments(sql.trim());
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (trimmed.contains(";")) {
            throw new BusinessException("A0403", "安全管控拦截：ClickHouse 只读查询禁止多语句拼接");
        }
        String[] parts = trimmed.split("\\s+", 2);
        String firstWord = parts[0].toUpperCase(Locale.ROOT);
        if (!CLICKHOUSE_ALLOWED_PREFIXES.contains(firstWord)) {
            throw new BusinessException("A0403", "安全管控拦截：ClickHouse 在线查询仅允许 SELECT / WITH / SHOW / DESCRIBE / EXPLAIN 只读语句");
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (upper.contains(" INTO OUTFILE") || upper.contains(" FORMAT ") || upper.contains(" SYSTEM ")
                || upper.contains(" INSERT ") || upper.contains(" DROP ") || upper.contains(" ALTER ")
                || upper.contains(" TRUNCATE ") || upper.contains(" DETACH ") || upper.contains(" KILL ")) {
            throw new BusinessException("A0403", "安全管控拦截：ClickHouse 查询包含禁止的写入、导出或格式化指令");
        }
    }

    private SqlQueryResult executeClickHouse(DbInstance instance, String dbName, String sql,
                                             String password, int timeoutSec, int maxRows) {
        validateClickHouseReadOnlySql(sql);
        long start = System.currentTimeMillis();
        String trimmed = SqlQueryService.stripLeadingComments(sql.trim());
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        String targetDb = (dbName != null && !dbName.isBlank()) ? dbName.trim() : instance.getDatabaseName();
        String httpBase = normalizeClickHouseBaseUrl(instance.getJdbcUrl());
        String queryBody = trimmed + " FORMAT JSON";

        StringBuilder uriBuilder = new StringBuilder(httpBase);
        uriBuilder.append(httpBase.contains("?") ? "&" : "?")
                .append("readonly=1")
                .append("&max_execution_time=").append(Math.max(3, timeoutSec))
                .append("&max_result_rows=").append(Math.max(1, maxRows))
                .append("&result_overflow_mode=break");
        if (targetDb != null && !targetDb.isBlank()) {
            uriBuilder.append("&database=").append(URLEncoder.encode(targetDb, StandardCharsets.UTF_8));
        }

        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(URI.create(uriBuilder.toString()))
                    .timeout(Duration.ofSeconds(Math.max(5, timeoutSec + 2)))
                    .header("Content-Type", "text/plain; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(queryBody, StandardCharsets.UTF_8));
            if (instance.getUsername() != null && !instance.getUsername().isBlank()) {
                rb.header("X-ClickHouse-User", instance.getUsername().trim());
            }
            if (password != null && !password.isEmpty()) {
                rb.header("X-ClickHouse-Key", password);
            }
            HttpResponse<String> resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new BusinessException("A0400", "ClickHouse 查询失败（HTTP " + resp.statusCode() + "）：" + truncate(resp.body(), 240));
            }
            JsonNode root = objectMapper.readTree(resp.body());
            List<String> columns = new ArrayList<>();
            for (JsonNode meta : root.path("meta")) {
                columns.add(meta.path("name").asText("col"));
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (JsonNode rowNode : root.path("data")) {
                if (rows.size() >= maxRows) break;
                Map<String, Object> row = new LinkedHashMap<>();
                for (String col : columns) {
                    JsonNode cell = rowNode.path(col);
                    row.put(col, cell.isMissingNode() || cell.isNull() ? "NULL" : (cell.isValueNode() ? cell.asText() : cell.toString()));
                }
                rows.add(row);
            }
            return SqlQueryResult.builder()
                    .success(true)
                    .databaseName(targetDb)
                    .sql(trimmed)
                    .columns(columns)
                    .rows(rows)
                    .totalRows(rows.size())
                    .durationMs(System.currentTimeMillis() - start)
                    .routeNode("CLICKHOUSE_RO")
                    .routeDescription("已通过 ClickHouse 只读 HTTP 接口执行（readonly=1）")
                    .build();
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0500", "ClickHouse 查询执行异常：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ Redis

    public static List<String> parseAndValidateRedisCommand(String rawCommand) {
        if (rawCommand == null || rawCommand.isBlank()) {
            throw new BusinessException("A0400", "请输入 Redis 只读命令（例如：GET mykey、HGETALL user:1、SCAN 0 MATCH user:* COUNT 50）");
        }
        String line = rawCommand.trim();
        if (line.contains("\n") || line.contains("\r")) {
            throw new BusinessException("A0403", "安全管控拦截：Redis 在线查询一次仅允许执行单条只读命令");
        }
        List<String> tokens = new ArrayList<>();
        Matcher m = TOKEN_PATTERN.matcher(line);
        while (m.find()) {
            if (m.group(1) != null) tokens.add(m.group(1));
            else if (m.group(2) != null) tokens.add(m.group(2));
            else tokens.add(m.group(3));
        }
        if (tokens.isEmpty()) {
            throw new BusinessException("A0400", "Redis 命令不能为空");
        }
        String cmd = tokens.get(0).toUpperCase(Locale.ROOT);
        if (!REDIS_READ_ONLY_COMMANDS.contains(cmd)) {
            throw new BusinessException("A0403", "安全管控拦截：Redis 在线工作台仅开放只读命令白名单（GET/MGET/HGET/HGETALL/LRANGE/SMEMBERS/ZRANGE/TTL/TYPE/SCAN/DBSIZE/INFO 等），已拒绝【" + cmd + "】");
        }
        tokens.set(0, cmd);
        return tokens;
    }

    private SqlQueryResult executeRedis(DbInstance instance, String dbName, String rawCommand,
                                        String password, int timeoutSec, int maxRows) {
        List<String> tokens = parseAndValidateRedisCommand(rawCommand);
        String cmd = tokens.get(0);
        long start = System.currentTimeMillis();

        Integer dbIndex = null;
        if (dbName != null && dbName.trim().matches("\\d+")) {
            dbIndex = Integer.parseInt(dbName.trim());
        }
        RedisURI uri = buildRedisUri(instance.getJdbcUrl(), instance.getUsername(), password, timeoutSec, dbIndex);
        RedisClient client = RedisClient.create(uri);
        try (StatefulRedisConnection<String, String> conn = client.connect()) {
            RedisCommands<String, String> sync = conn.sync();
            List<String> columns = new ArrayList<>();
            List<Map<String, Object>> rows = new ArrayList<>();

            switch (cmd) {
                case "PING" -> {
                    columns.add("result");
                    rows.add(Map.of("result", String.valueOf(sync.ping())));
                }
                case "DBSIZE" -> {
                    columns.add("dbsize");
                    rows.add(Map.of("dbsize", String.valueOf(sync.dbsize())));
                }
                case "INFO" -> {
                    String info = tokens.size() > 1 ? sync.info(tokens.get(1)) : sync.info();
                    columns.addAll(List.of("key", "value"));
                    for (String line : info.split("\\r?\\n")) {
                        if (line.isBlank() || line.startsWith("#")) continue;
                        int idx = line.indexOf(':');
                        if (idx > 0 && rows.size() < maxRows) {
                            Map<String, Object> r = new LinkedHashMap<>();
                            r.put("key", line.substring(0, idx));
                            r.put("value", line.substring(idx + 1));
                            rows.add(r);
                        }
                    }
                }
                case "GET" -> {
                    requireArgs(tokens, 2, "GET <key>");
                    columns.addAll(List.of("key", "value"));
                    String val = sync.get(tokens.get(1));
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("key", tokens.get(1));
                    r.put("value", val != null ? val : "NULL");
                    rows.add(r);
                }
                case "MGET" -> {
                    requireArgs(tokens, 2, "MGET <key1> [key2 ...]");
                    String[] keys = tokens.subList(1, tokens.size()).toArray(new String[0]);
                    columns.addAll(List.of("key", "value"));
                    for (KeyValue<String, String> kv : sync.mget(keys)) {
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("key", kv.getKey());
                        r.put("value", kv.hasValue() ? kv.getValue() : "NULL");
                        rows.add(r);
                    }
                }
                case "HGET" -> {
                    requireArgs(tokens, 3, "HGET <key> <field>");
                    columns.addAll(List.of("key", "field", "value"));
                    String v = sync.hget(tokens.get(1), tokens.get(2));
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("key", tokens.get(1));
                    r.put("field", tokens.get(2));
                    r.put("value", v != null ? v : "NULL");
                    rows.add(r);
                }
                case "HGETALL" -> {
                    requireArgs(tokens, 2, "HGETALL <key>");
                    columns.addAll(List.of("field", "value"));
                    for (Map.Entry<String, String> e : sync.hgetall(tokens.get(1)).entrySet()) {
                        if (rows.size() >= maxRows) break;
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("field", e.getKey());
                        r.put("value", e.getValue());
                        rows.add(r);
                    }
                }
                case "HKEYS" -> {
                    requireArgs(tokens, 2, "HKEYS <key>");
                    columns.add("field");
                    for (String f : sync.hkeys(tokens.get(1))) {
                        if (rows.size() >= maxRows) break;
                        rows.add(Map.of("field", f));
                    }
                }
                case "HLEN", "LLEN", "SCARD", "ZCARD", "TTL", "PTTL", "EXISTS" -> {
                    requireArgs(tokens, 2, cmd + " <key>");
                    columns.addAll(List.of("key", "result"));
                    Long res = switch (cmd) {
                        case "HLEN" -> sync.hlen(tokens.get(1));
                        case "LLEN" -> sync.llen(tokens.get(1));
                        case "SCARD" -> sync.scard(tokens.get(1));
                        case "ZCARD" -> sync.zcard(tokens.get(1));
                        case "TTL" -> sync.ttl(tokens.get(1));
                        case "PTTL" -> sync.pttl(tokens.get(1));
                        default -> sync.exists(tokens.get(1));
                    };
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("key", tokens.get(1));
                    r.put("result", String.valueOf(res));
                    rows.add(r);
                }
                case "TYPE" -> {
                    requireArgs(tokens, 2, "TYPE <key>");
                    columns.addAll(List.of("key", "type"));
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("key", tokens.get(1));
                    r.put("type", String.valueOf(sync.type(tokens.get(1))));
                    rows.add(r);
                }
                case "LRANGE" -> {
                    requireArgs(tokens, 4, "LRANGE <key> <start> <stop>");
                    long s = Long.parseLong(tokens.get(2));
                    long e = Long.parseLong(tokens.get(3));
                    columns.addAll(List.of("index", "value"));
                    List<String> list = sync.lrange(tokens.get(1), s, Math.min(e, s + maxRows - 1));
                    for (int i = 0; i < list.size() && rows.size() < maxRows; i++) {
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("index", s + i);
                        r.put("value", list.get(i));
                        rows.add(r);
                    }
                }
                case "SMEMBERS" -> {
                    requireArgs(tokens, 2, "SMEMBERS <key>");
                    columns.add("member");
                    for (String member : sync.smembers(tokens.get(1))) {
                        if (rows.size() >= maxRows) break;
                        rows.add(Map.of("member", member));
                    }
                }
                case "ZRANGE", "ZREVRANGE" -> {
                    requireArgs(tokens, 4, cmd + " <key> <start> <stop>");
                    long s = Long.parseLong(tokens.get(2));
                    long e = Long.parseLong(tokens.get(3));
                    columns.addAll(List.of("member", "score"));
                    List<ScoredValue<String>> vals = "ZRANGE".equals(cmd)
                            ? sync.zrangeWithScores(tokens.get(1), s, Math.min(e, s + maxRows - 1))
                            : sync.zrevrangeWithScores(tokens.get(1), s, Math.min(e, s + maxRows - 1));
                    for (ScoredValue<String> sv : vals) {
                        if (rows.size() >= maxRows) break;
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("member", sv.getValue());
                        r.put("score", sv.getScore());
                        rows.add(r);
                    }
                }
                case "ZSCORE" -> {
                    requireArgs(tokens, 3, "ZSCORE <key> <member>");
                    columns.addAll(List.of("member", "score"));
                    Double score = sync.zscore(tokens.get(1), tokens.get(2));
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("member", tokens.get(2));
                    r.put("score", score != null ? String.valueOf(score) : "NULL");
                    rows.add(r);
                }
                case "SCAN", "KEYS" -> {
                    String pattern = "*";
                    if ("KEYS".equals(cmd) && tokens.size() >= 2) {
                        pattern = tokens.get(1);
                    } else {
                        for (int i = 1; i < tokens.size() - 1; i++) {
                            if ("MATCH".equalsIgnoreCase(tokens.get(i))) {
                                pattern = tokens.get(i + 1);
                            }
                        }
                    }
                    // 即使输入 KEYS 也统一安全降级为有界 SCAN，防止阻塞线上 Redis 主线程
                    KeyScanCursor<String> cursor = sync.scan(ScanArgs.Builder.matches(pattern).limit(Math.min(maxRows, 500)));
                    columns.add("key");
                    for (String k : cursor.getKeys()) {
                        if (rows.size() >= maxRows) break;
                        rows.add(Map.of("key", k));
                    }
                }
                default -> throw new BusinessException("A0403", "不支持的 Redis 只读命令：" + cmd);
            }

            return SqlQueryResult.builder()
                    .success(true)
                    .databaseName(dbIndex != null ? "db" + dbIndex : "db0")
                    .sql(rawCommand.trim())
                    .columns(columns)
                    .rows(rows)
                    .totalRows(rows.size())
                    .durationMs(System.currentTimeMillis() - start)
                    .routeNode("REDIS_RO")
                    .routeDescription("已通过 Redis 只读命令白名单安全执行")
                    .build();
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0500", "Redis 查询执行失败：" + e.getMessage());
        } finally {
            client.shutdown();
        }
    }

    // ------------------------------------------------------------------ MongoDB

    public static JsonNode parseAndValidateMongoQuery(ObjectMapper mapper, String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new BusinessException("A0400", "请输入 MongoDB JSON 查询指令，例如：{\"collection\":\"users\",\"operation\":\"find\",\"filter\":{},\"limit\":20}");
        }
        try {
            JsonNode root = mapper.readTree(rawJson.trim());
            if (!root.isObject()) {
                throw new BusinessException("A0400", "MongoDB 查询必须为 JSON 对象格式");
            }
            String op = root.path("operation").asText("find").trim().toLowerCase(Locale.ROOT);
            if (!"find".equals(op) && !"count".equals(op) && !"listcollections".equals(op)) {
                throw new BusinessException("A0403", "安全管控拦截：MongoDB 在线查询仅开放 find / count / listCollections 只读操作，已拒绝【" + op + "】");
            }
            String text = rawJson.toLowerCase(Locale.ROOT);
            if (text.contains("\"$out\"") || text.contains("\"$merge\"") || text.contains("\"$where\"") || text.contains("\"$function\"")) {
                throw new BusinessException("A0403", "安全管控拦截：MongoDB 查询禁止包含 $where / $function / $out / $merge 高危操作符");
            }
            if (!"listcollections".equals(op) && root.path("collection").asText("").isBlank()) {
                throw new BusinessException("A0400", "MongoDB 查询必须指定 collection 集合名称");
            }
            return root;
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0400", "MongoDB 查询 JSON 格式解析失败：" + e.getMessage());
        }
    }

    private SqlQueryResult executeMongo(DbInstance instance, String dbName, String queryJson,
                                        String password, int timeoutSec, int maxRows) {
        JsonNode spec = parseAndValidateMongoQuery(objectMapper, queryJson);
        String op = spec.path("operation").asText("find").trim().toLowerCase(Locale.ROOT);
        String targetDb = (dbName != null && !dbName.isBlank()) ? dbName.trim()
                : (instance.getDatabaseName() != null && !instance.getDatabaseName().isBlank() ? instance.getDatabaseName().trim() : "admin");
        long start = System.currentTimeMillis();

        try (MongoClient client = createMongoClient(instance.getJdbcUrl(), instance.getUsername(), password, timeoutSec)) {
            MongoDatabase db = client.getDatabase(targetDb);
            List<String> columns = new ArrayList<>();
            List<Map<String, Object>> rows = new ArrayList<>();

            if ("listcollections".equals(op)) {
                columns.add("collection");
                for (String name : db.listCollectionNames()) {
                    if (rows.size() >= maxRows) break;
                    rows.add(Map.of("collection", name));
                }
            } else {
                String collName = spec.path("collection").asText().trim();
                MongoCollection<Document> coll = db.getCollection(collName);
                Document filter = spec.has("filter") && spec.get("filter").isObject()
                        ? Document.parse(spec.get("filter").toString()) : new Document();
                if ("count".equals(op)) {
                    columns.add("count");
                    rows.add(Map.of("count", coll.countDocuments(filter)));
                } else {
                    int reqLimit = spec.path("limit").asInt(Math.min(50, maxRows));
                    int effectiveLimit = Math.max(1, Math.min(reqLimit, maxRows));
                    FindIterable<Document> it = coll.find(filter)
                            .limit(effectiveLimit)
                            .maxTime(Math.max(3, timeoutSec), TimeUnit.SECONDS);
                    if (spec.has("projection") && spec.get("projection").isObject()) {
                        it = it.projection(Document.parse(spec.get("projection").toString()));
                    }
                    if (spec.has("sort") && spec.get("sort").isObject()) {
                        it = it.sort(Document.parse(spec.get("sort").toString()));
                    }
                    Set<String> colSet = new LinkedHashSet<>();
                    for (Document doc : it) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (Map.Entry<String, Object> e : doc.entrySet()) {
                            colSet.add(e.getKey());
                            Object v = e.getValue();
                            row.put(e.getKey(), v == null ? "NULL" : (v instanceof Document d ? d.toJson() : String.valueOf(v)));
                        }
                        rows.add(row);
                    }
                    columns.addAll(colSet);
                    if (columns.isEmpty()) {
                        columns.add("_id");
                    }
                }
            }

            return SqlQueryResult.builder()
                    .success(true)
                    .databaseName(targetDb)
                    .sql(queryJson.trim())
                    .columns(columns)
                    .rows(rows)
                    .totalRows(rows.size())
                    .durationMs(System.currentTimeMillis() - start)
                    .routeNode("MONGODB_RO")
                    .routeDescription("已通过 MongoDB 只读查询引擎安全执行")
                    .build();
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0500", "MongoDB 查询执行失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ Helpers

    private static String normalizeClickHouseBaseUrl(String raw) {
        String u = raw != null ? raw.trim() : "";
        if (u.toLowerCase(Locale.ROOT).startsWith("jdbc:clickhouse://")) {
            u = "http://" + u.substring("jdbc:clickhouse://".length());
        }
        return u;
    }

    private static RedisURI buildRedisUri(String url, String username, String password, int timeoutSec, Integer dbIndex) {
        RedisURI parsed = RedisURI.create(url);
        RedisURI.Builder builder = RedisURI.builder(parsed).withTimeout(Duration.ofSeconds(Math.max(3, timeoutSec)));
        if (dbIndex != null && dbIndex >= 0) {
            builder.withDatabase(dbIndex);
        }
        if (password != null && !password.isEmpty()) {
            if (username != null && !username.isBlank() && !"default".equalsIgnoreCase(username.trim())) {
                builder.withAuthentication(username.trim(), password);
            } else {
                builder.withPassword(password.toCharArray());
            }
        }
        return builder.build();
    }

    private static MongoClient createMongoClient(String url, String username, String password, int timeoutSec) {
        MongoClientSettings.Builder settings = MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(url))
                .applyToClusterSettings(b -> b.serverSelectionTimeout(Math.max(3, timeoutSec), TimeUnit.SECONDS))
                .applyToSocketSettings(b -> b.connectTimeout(4, TimeUnit.SECONDS).readTimeout(Math.max(5, timeoutSec), TimeUnit.SECONDS));
        if (username != null && !username.isBlank() && password != null && !password.isEmpty()) {
            settings.credential(MongoCredential.createCredential(username.trim(), "admin", password.toCharArray()));
        }
        return MongoClients.create(settings.build());
    }

    private static void requireArgs(List<String> tokens, int minCount, String usage) {
        if (tokens.size() < minCount) {
            throw new BusinessException("A0400", "Redis 命令参数不足，用法：" + usage);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
