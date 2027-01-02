package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.rollback.SqlLiteral;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * 纯 Java MySQL 二进制日志（Binlog v4 ROW 格式）协议帧解码器与直连 {@code COM_BINLOG_DUMP} 客户端
 * <p>
 * 1. 二进制事件帧解析：支持 {@code FORMAT_DESCRIPTION_EVENT (0x0f)}、{@code QUERY_EVENT (0x02)}、
 *    {@code ROTATE_EVENT (0x04)}、{@code XID_EVENT (0x10)}、{@code TABLE_MAP_EVENT (0x13)}、
 *    {@code WRITE_ROWS_EVENT_V1/V2 (0x17/0x1e)}、{@code UPDATE_ROWS_EVENT_V1/V2 (0x18/0x1f)} 与
 *    {@code DELETE_ROWS_EVENT_V1/V2 (0x19/0x20)}，完整解析 NULL 位图、列元数据与行级前后镜像；
 * 2. 列值二进制解码：支持 TINY/SHORT/INT24/LONG/LONGLONG/FLOAT/DOUBLE/VARCHAR/VAR_STRING/STRING/
 *    NEWDECIMAL/DATETIME2/TIMESTAMP2/DATE/TIME2/YEAR/BIT/BLOB/TEXT/ENUM/SET；
 * 3. 网络复制协议客户端：实现有界超时的 MySQL v10 握手认证（{@code mysql_native_password} 与
 *    {@code caching_sha2_password} 快速认证及认证切换）与 {@code COM_BINLOG_DUMP (0x12)} 非阻塞拉流；
 * 4. 逆向闪回补偿：将解码出的行级前后镜像及文本/实时事件流按 LIFO 倒序转换为严格转义的 Undo SQL。
 * </p>
 */
@Slf4j
@Service
public class MysqlBinaryLogPacketDecoder {

    // Binlog v4 文件头魔数 (\xfe'b''i''n')
    public static final byte[] BINLOG_MAGIC = new byte[]{(byte) 0xfe, 0x62, 0x69, 0x6e};
    public static final int COMMON_HEADER_LEN = 19;

    // Binlog 事件类型码
    public static final int EVENT_QUERY = 0x02;
    public static final int EVENT_ROTATE = 0x04;
    public static final int EVENT_FORMAT_DESCRIPTION = 0x0f;
    public static final int EVENT_XID = 0x10;
    public static final int EVENT_TABLE_MAP = 0x13;
    public static final int EVENT_WRITE_ROWS_V1 = 0x17;
    public static final int EVENT_UPDATE_ROWS_V1 = 0x18;
    public static final int EVENT_DELETE_ROWS_V1 = 0x19;
    public static final int EVENT_WRITE_ROWS_V2 = 0x1e;
    public static final int EVENT_UPDATE_ROWS_V2 = 0x1f;
    public static final int EVENT_DELETE_ROWS_V2 = 0x20;
    public static final int EVENT_GTID_LOG = 0x21;
    public static final int EVENT_ANONYMOUS_GTID = 0x22;

    // MySQL 字段类型枚举 (enum_field_types)
    public static final int MYSQL_TYPE_DECIMAL = 0;
    public static final int MYSQL_TYPE_TINY = 1;
    public static final int MYSQL_TYPE_SHORT = 2;
    public static final int MYSQL_TYPE_LONG = 3;
    public static final int MYSQL_TYPE_FLOAT = 4;
    public static final int MYSQL_TYPE_DOUBLE = 5;
    public static final int MYSQL_TYPE_NULL = 6;
    public static final int MYSQL_TYPE_TIMESTAMP = 7;
    public static final int MYSQL_TYPE_LONGLONG = 8;
    public static final int MYSQL_TYPE_INT24 = 9;
    public static final int MYSQL_TYPE_DATE = 10;
    public static final int MYSQL_TYPE_TIME = 11;
    public static final int MYSQL_TYPE_DATETIME = 12;
    public static final int MYSQL_TYPE_YEAR = 13;
    public static final int MYSQL_TYPE_VARCHAR = 15;
    public static final int MYSQL_TYPE_BIT = 16;
    public static final int MYSQL_TYPE_TIMESTAMP2 = 17;
    public static final int MYSQL_TYPE_DATETIME2 = 18;
    public static final int MYSQL_TYPE_TIME2 = 19;
    public static final int MYSQL_TYPE_JSON = 245;
    public static final int MYSQL_TYPE_NEWDECIMAL = 246;
    public static final int MYSQL_TYPE_ENUM = 247;
    public static final int MYSQL_TYPE_SET = 248;
    public static final int MYSQL_TYPE_TINY_BLOB = 249;
    public static final int MYSQL_TYPE_MEDIUM_BLOB = 250;
    public static final int MYSQL_TYPE_LONG_BLOB = 251;
    public static final int MYSQL_TYPE_BLOB = 252;
    public static final int MYSQL_TYPE_VAR_STRING = 253;
    public static final int MYSQL_TYPE_STRING = 254;
    public static final int MYSQL_TYPE_GEOMETRY = 255;

    // MySQL Wire Protocol 常量
    private static final int COM_QUERY = 0x03;
    private static final int COM_BINLOG_DUMP = 0x12;
    private static final int BINLOG_DUMP_NON_BLOCK = 0x0001;
    private static final int CLIENT_LONG_PASSWORD = 0x00000001;
    private static final int CLIENT_LONG_FLAG = 0x00000004;
    private static final int CLIENT_PROTOCOL_41 = 0x00000200;
    private static final int CLIENT_TRANSACTIONS = 0x00002000;
    private static final int CLIENT_SECURE_CONNECTION = 0x00008000;
    private static final int CLIENT_PLUGIN_AUTH = 0x00080000;
    private static final int MAX_WIRE_PACKET_BYTES = 16 * 1024 * 1024;
    private static final int MAX_STREAM_EVENTS_CAP = 5000;
    private static final int MIN_TIMEOUT_MS = 500;
    private static final int MAX_TIMEOUT_MS = 30_000;
    private static final int PROBE_TIMEOUT_SEC = 15;
    private static final Pattern SAFE_BINLOG_FILE = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

    private static final int[] NEWDECIMAL_COMPRESSED_BYTES = {0, 1, 1, 2, 2, 3, 3, 4, 4, 4};
    private static final long DATETIME2_OFFSET = 0x8000000000L;
    private static final int TIME2_OFFSET = 0x800000;
    private static final DateTimeFormatter UTC_TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    public record TableMapMeta(
            long tableId,
            String schemaName,
            String tableName,
            int[] columnTypes,
            int[] columnMetadata,
            byte[] nullBitmap,
            List<String> optionalColumnNames,
            boolean[] unsignedFlags) {
    }

    public record DecodedRowChange(
            String operationType,
            String schemaName,
            String tableName,
            long tableId,
            long eventTimestamp,
            long nextPosition,
            LinkedHashMap<String, Object> beforeRow,
            LinkedHashMap<String, Object> afterRow) {
    }

    public record DecodedBinlogEvent(
            long timestamp,
            int eventType,
            String eventTypeName,
            long serverId,
            long eventLength,
            long nextPosition,
            int flags,
            String schemaName,
            String tableName,
            Long tableId,
            String querySql,
            List<DecodedRowChange> rowChanges) {
    }

    public record BinlogDecodeResult(
            String serverVersion,
            int binlogVersion,
            boolean checksumEnabled,
            List<DecodedBinlogEvent> events,
            List<DecodedRowChange> rowChanges,
            Map<Long, TableMapMeta> tableMaps,
            int skippedEvents,
            String warning) {
    }

    /**
     * 解码状态上下文，支持单帧流式解码（{@code COM_BINLOG_DUMP}）与整段字节流解码复用。
     */
    public static final class StreamDecodeContext {
        String serverVersion = "";
        int binlogVersion = 4;
        int headerLength = COMMON_HEADER_LEN;
        byte[] postHeaderLengths = new byte[0];
        boolean checksumEnabled = false;
        final Map<Long, TableMapMeta> tableMaps = new LinkedHashMap<>();
        final List<DecodedBinlogEvent> events = new ArrayList<>();
        final List<DecodedRowChange> rowChanges = new ArrayList<>();
        int skippedEvents = 0;
        String warning = "";
    }

    public record HostPort(String host, int port) {
    }

    /**
     * 从实例配置或 JDBC URL 安全解析目标 MySQL 主机与端口（默认 3306）。
     */
    public static HostPort resolveMysqlHostPort(String explicitHost, Integer explicitPort, String jdbcUrl) {
        if (explicitHost != null && !explicitHost.isBlank()) {
            int p = (explicitPort != null && explicitPort > 0 && explicitPort <= 65535) ? explicitPort : 3306;
            return new HostPort(explicitHost.trim(), p);
        }
        if (jdbcUrl != null && !jdbcUrl.isBlank()) {
            Matcher m = Pattern.compile("^jdbc:[a-z0-9:_-]+://([^/:?#]+)(?::(\\d{1,5}))?", Pattern.CASE_INSENSITIVE)
                    .matcher(jdbcUrl.trim());
            if (m.find()) {
                String h = m.group(1).trim();
                int p = m.group(2) != null ? Integer.parseInt(m.group(2)) : 3306;
                if (!h.isEmpty() && p > 0 && p <= 65535) {
                    return new HostPort(h, p);
                }
            }
        }
        throw new BusinessException("A0400", "无法从目标实例配置中解析有效的 MySQL 主机地址与端口");
    }

    /**
     * 实时直连 MySQL/MariaDB/OceanBase 采集 Binlog 事件与表结构，遇 ROW 格式或显式启用协议时自动升级至 {@code COM_BINLOG_DUMP} 解码。
     */
    public static Map<String, Object> extractMysqlLiveBinlog(TargetDataSourceManager targetDataSourceManager,
                                                             DbInstance instance,
                                                             String password,
                                                             String dialect,
                                                             String dbName,
                                                             String tableName,
                                                             EnterprisePowerOpsService.LiveFlashbackExtractRequest req,
                                                             int limit) {
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dialect, instance.getJdbcUrl(), dbName);
        Map<String, Object> masterStatus = new LinkedHashMap<>();
        List<Map<String, Object>> binlogFiles = new ArrayList<>();
        List<EnterprisePowerOpsService.LiveBinlogEventRow> rawEvents = new ArrayList<>();
        List<String> boundColumns = new ArrayList<>();
        List<String> pkColumns = req.getPrimaryKeyColumns() != null
                ? req.getPrimaryKeyColumns().stream().filter(s -> s != null && !s.isBlank())
                .map(c -> EnterprisePowerOpsService.validateIdentifier(c, "主键列")).toList()
                : new ArrayList<>();
        String probeStatus = "LIVE_EXTRACTED";
        String probeMessage = "已通过网络实时拉取 Binlog 事件并绑定表结构元数据";

        if (req.getBinaryBinlogBase64() != null && !req.getBinaryBinlogBase64().isBlank()) {
            if (!dbName.isEmpty() && !tableName.isEmpty() && targetDataSourceManager != null) {
                try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, 8)) {
                    List<String> probedPks = fetchTableColumnsAndPks(conn, dbName, tableName, boundColumns);
                    if (pkColumns.isEmpty() && !probedPks.isEmpty()) pkColumns = probedPks;
                } catch (Exception ignored) {
                }
            }
            BinlogDecodeResult decoded = decodeBinlogBase64(req.getBinaryBinlogBase64(), dbName, tableName, boundColumns);
            Map<String, Object> out = buildUndoFromDecodedRows(decoded, dbName, tableName, boundColumns, pkColumns, dialect);
            out.put("mode", "LIVE_MYSQL_BINLOG_BINARY");
            out.put("tableColumns", boundColumns);
            out.put("primaryKeyColumns", pkColumns);
            out.put("binaryProtocolUsed", true);
            out.put("probeMessage", "已直接通过二进制协议帧解码离线 ROW Binlog 并生成逆向补偿 SQL");
            return out;
        }

        String resolvedBinlogFile = req.getBinlogFile() != null ? req.getBinlogFile().trim() : "";
        long resolvedStartPos = req.getStartPosition() != null && req.getStartPosition() >= 4L ? req.getStartPosition() : 4L;
        Long resolvedEndPos = req.getEndPosition();

        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            try { conn.setReadOnly(true); } catch (Exception ignored) {}

            boolean masterQueried = false;
            for (String statusSql : List.of("SHOW MASTER STATUS", "SHOW BINARY LOG STATUS")) {
                try (Statement st = conn.createStatement()) {
                    st.setQueryTimeout(8);
                    try (ResultSet rs = st.executeQuery(statusSql)) {
                        if (rs.next()) {
                            masterStatus.put("file", safeStr(rs.getString(1)));
                            masterStatus.put("position", rs.getLong(2));
                            ResultSetMetaData md = rs.getMetaData();
                            if (md.getColumnCount() >= 5) {
                                masterStatus.put("executedGtidSet", safeStr(rs.getString(5)));
                            }
                            masterQueried = true;
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(8);
                try (ResultSet rs = st.executeQuery("SHOW BINARY LOGS")) {
                    while (rs.next()) {
                        Map<String, Object> f = new LinkedHashMap<>();
                        f.put("logName", safeStr(rs.getString(1)));
                        f.put("fileSize", rs.getLong(2));
                        binlogFiles.add(f);
                    }
                }
            } catch (Exception ignored) {
            }

            if (resolvedBinlogFile.isEmpty() && masterStatus.get("file") != null) {
                resolvedBinlogFile = String.valueOf(masterStatus.get("file"));
            }
            if (resolvedBinlogFile.isEmpty() && !binlogFiles.isEmpty()) {
                resolvedBinlogFile = String.valueOf(binlogFiles.get(binlogFiles.size() - 1).get("logName"));
            }
            if (!resolvedBinlogFile.isEmpty() && !SAFE_BINLOG_FILE.matcher(resolvedBinlogFile).matches()) {
                throw new BusinessException("A0400", "非法的 Binlog 文件名：" + resolvedBinlogFile);
            }

            if (!resolvedBinlogFile.isEmpty() && !Boolean.TRUE.equals(req.getUseBinaryDumpProtocol())) {
                String eventsSql = "SHOW BINLOG EVENTS IN '" + resolvedBinlogFile + "' FROM " + resolvedStartPos + " LIMIT " + limit;
                try (Statement st = conn.createStatement()) {
                    st.setQueryTimeout(PROBE_TIMEOUT_SEC);
                    try (ResultSet rs = st.executeQuery(eventsSql)) {
                        while (rs.next()) {
                            long pos = rs.getLong("Pos");
                            long endLogPos = rs.getLong("End_log_pos");
                            if (resolvedEndPos != null && resolvedEndPos > 0 && pos > resolvedEndPos) {
                                break;
                            }
                            rawEvents.add(new EnterprisePowerOpsService.LiveBinlogEventRow(
                                    safeStr(rs.getString("Log_name")), pos,
                                    safeStr(rs.getString("Event_type")), rs.getLong("Server_id"),
                                    endLogPos, safeStr(rs.getString("Info"))));
                        }
                    }
                }
            } else if (resolvedBinlogFile.isEmpty() && !masterQueried) {
                probeStatus = "BINLOG_DISABLED_OR_NO_PRIVILEGE";
                probeMessage = "目标实例未开启 Binlog 或账号缺少 REPLICATION CLIENT / SHOW BINARY LOGS 权限";
            }

            if (!dbName.isEmpty() && !tableName.isEmpty()) {
                List<String> probedPks = fetchTableColumnsAndPks(conn, dbName, tableName, boundColumns);
                if (pkColumns.isEmpty() && !probedPks.isEmpty()) {
                    pkColumns = probedPks;
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            log.warn("实时拉取 MySQL Binlog 事件失败 ({}): {}", instance.getName(), ex.getMessage());
            probeStatus = "DEGRADED";
            probeMessage = "实时拉取 Binlog 事件降级：" + SqlQueryService.sanitizeDbError(ex);
        }

        Map<String, Object> parsed = parseLiveMysqlBinlogEvents(rawEvents, dbName, tableName, boundColumns, pkColumns, dialect);
        boolean needsBinaryDump = Boolean.TRUE.equals(req.getUseBinaryDumpProtocol())
                || (parsed.get("summary") instanceof Map<?, ?> s && Boolean.TRUE.equals(s.get("needsBinaryDump")));

        if (needsBinaryDump && !resolvedBinlogFile.isEmpty()) {
            try {
                HostPort hp = resolveMysqlHostPort(instance.getHost(), instance.getPort(), instance.getJdbcUrl());
                int timeoutMs = req.getBinaryDumpTimeoutMs() != null ? req.getBinaryDumpTimeoutMs() : 6000;
                BinlogDecodeResult binDecoded = streamBinlogDumpPackets(
                        hp.host(), hp.port(), instance.getUsername(), password,
                        resolvedBinlogFile, resolvedStartPos, resolvedEndPos,
                        limit, timeoutMs, dbName, tableName, boundColumns);
                if (!binDecoded.rowChanges().isEmpty() || Boolean.TRUE.equals(req.getUseBinaryDumpProtocol())) {
                    parsed = buildUndoFromDecodedRows(binDecoded, dbName, tableName, boundColumns, pkColumns, dialect);
                    parsed.put("binaryProtocolUsed", true);
                    probeStatus = binDecoded.rowChanges().isEmpty() ? "LIVE_BINARY_NO_ROWS" : "LIVE_BINARY_ROW_DECODED";
                    probeMessage = binDecoded.rowChanges().isEmpty()
                            ? "已通过原生 COM_BINLOG_DUMP 二进制协议拉取事件，范围内未命中目标表行变更"
                            : "已通过原生 COM_BINLOG_DUMP 二进制协议解码 ROW 行前后镜像并生成 LIFO 逆向补偿 SQL";
                }
            } catch (Exception binEx) {
                log.debug("COM_BINLOG_DUMP 二进制协议拉流降级保留 SHOW BINLOG EVENTS 结果: {}", binEx.getMessage());
                parsed.put("binaryProtocolFallbackReason", binEx.getMessage());
            }
        }

        parsed.put("mode", Boolean.TRUE.equals(parsed.get("binaryProtocolUsed")) ? "LIVE_MYSQL_BINLOG_BINARY" : "LIVE_MYSQL_BINLOG");
        parsed.put("masterStatus", masterStatus);
        parsed.put("binlogFiles", binlogFiles);
        parsed.put("tableColumns", boundColumns);
        parsed.put("primaryKeyColumns", pkColumns);
        parsed.put("probeStatus", probeStatus);
        parsed.put("probeMessage", probeMessage);
        return parsed;
    }

    private static List<String> fetchTableColumnsAndPks(Connection conn, String dbName, String tableName, List<String> outColumns) {
        List<String> pks = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COLUMN_NAME, COLUMN_KEY FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION")) {
            ps.setQueryTimeout(8);
            ps.setString(1, dbName);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String col = rs.getString(1);
                    String key = rs.getString(2);
                    if (col != null && EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(col).matches()) {
                        outColumns.add(col);
                        if ("PRI".equalsIgnoreCase(key)) {
                            pks.add(col);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return pks;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    // =========================================================================
    // 1. 离线二进制 Binlog 字节流 / Base64 解码入口
    // =========================================================================

    public static BinlogDecodeResult decodeBinlogBase64(String base64Payload,
                                                        String filterDb,
                                                        String filterTable,
                                                        List<String> overrideColumnNames) {
        if (base64Payload == null || base64Payload.isBlank()) {
            throw new BusinessException("A0400", "二进制 Binlog Base64 内容不能为空");
        }
        String cleaned = base64Payload.replaceAll("\\s+", "");
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(cleaned);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException("A0400", "Base64 编码格式非法，无法解码二进制 Binlog 字节块");
        }
        return decodeBinlogBytes(raw, filterDb, filterTable, overrideColumnNames);
    }

    public static BinlogDecodeResult decodeBinlogBytes(byte[] rawBytes) {
        return decodeBinlogBytes(rawBytes, null, null, null);
    }

    public static BinlogDecodeResult decodeBinlogBytes(byte[] rawBytes,
                                                       String filterDb,
                                                       String filterTable,
                                                       List<String> overrideColumnNames) {
        if (rawBytes == null || rawBytes.length < COMMON_HEADER_LEN) {
            throw new BusinessException("A0400", "二进制 Binlog 字节长度不足，至少需要 19 字节事件帧头");
        }
        StreamDecodeContext ctx = new StreamDecodeContext();
        int offset = 0;
        if (rawBytes.length >= 4
                && rawBytes[0] == BINLOG_MAGIC[0]
                && rawBytes[1] == BINLOG_MAGIC[1]
                && rawBytes[2] == BINLOG_MAGIC[2]
                && rawBytes[3] == BINLOG_MAGIC[3]) {
            offset = 4;
        }

        List<String> safeOverrideCols = sanitizeColumnNames(overrideColumnNames);
        while (offset + COMMON_HEADER_LEN <= rawBytes.length) {
            long eventLenLong = readUInt32LE(rawBytes, offset + 9);
            if (eventLenLong < COMMON_HEADER_LEN || offset + eventLenLong > rawBytes.length) {
                ctx.skippedEvents++;
                if (ctx.warning.isEmpty()) {
                    ctx.warning = "尾部存在不完整的二进制事件帧，已截断保留此前解码结果";
                }
                break;
            }
            int eventLen = (int) eventLenLong;
            decodeSingleEventFrame(rawBytes, offset, eventLen, ctx, filterDb, filterTable, safeOverrideCols);
            offset += eventLen;
        }
        return new BinlogDecodeResult(
                ctx.serverVersion,
                ctx.binlogVersion,
                ctx.checksumEnabled,
                Collections.unmodifiableList(ctx.events),
                Collections.unmodifiableList(ctx.rowChanges),
                Collections.unmodifiableMap(ctx.tableMaps),
                ctx.skippedEvents,
                ctx.warning);
    }

    // =========================================================================
    // 2. 纯 Java MySQL v10 协议握手与 COM_BINLOG_DUMP (0x12) 实时拉流客户端
    // =========================================================================

    public static BinlogDecodeResult streamBinlogDumpPackets(String host,
                                                             int port,
                                                             String username,
                                                             String password,
                                                             String binlogFile,
                                                             long startPosition,
                                                             int maxEvents,
                                                             int timeoutMs) {
        return streamBinlogDumpPackets(host, port, username, password, binlogFile,
                startPosition, null, maxEvents, timeoutMs, null, null, null);
    }

    public static BinlogDecodeResult streamBinlogDumpPackets(String host,
                                                             int port,
                                                             String username,
                                                             String password,
                                                             String binlogFile,
                                                             long startPosition,
                                                             Long endPosition,
                                                             int maxEvents,
                                                             int timeoutMs,
                                                             String filterDb,
                                                             String filterTable,
                                                             List<String> overrideColumnNames) {
        if (host == null || host.isBlank()) {
            throw new BusinessException("A0400", "目标 MySQL 主机地址不能为空");
        }
        if (port <= 0 || port > 65535) {
            throw new BusinessException("A0400", "目标 MySQL 端口非法：" + port);
        }
        if (binlogFile == null || binlogFile.isBlank()) {
            throw new BusinessException("A0400", "目标 Binlog 文件名不能为空");
        }
        int boundedEvents = Math.max(1, Math.min(maxEvents > 0 ? maxEvents : 200, MAX_STREAM_EVENTS_CAP));
        int boundedTimeoutMs = Math.max(MIN_TIMEOUT_MS, Math.min(timeoutMs > 0 ? timeoutMs : 6000, MAX_TIMEOUT_MS));
        long effectiveStartPos = Math.max(4L, startPosition);
        List<String> safeOverrideCols = sanitizeColumnNames(overrideColumnNames);
        StreamDecodeContext ctx = new StreamDecodeContext();
        long deadlineMs = System.currentTimeMillis() + boundedTimeoutMs;

        Socket socket = null;
        try {
            socket = new Socket();
            int connectTimeout = Math.min(boundedTimeoutMs, 4000);
            socket.connect(new InetSocketAddress(host.trim(), port), connectTimeout);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(Math.max(300, Math.min(boundedTimeoutMs, 3000)));

            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 16384);
            BufferedOutputStream out = new BufferedOutputStream(socket.getOutputStream(), 8192);

            // Step 1: MySQL v10 服务端握手包
            MysqlWirePacket greeting = readMysqlPacket(in);
            if (greeting == null || greeting.payload.length == 0) {
                throw new BusinessException("A0502", "目标 MySQL 服务端未返回有效握手包");
            }
            if ((greeting.payload[0] & 0xFF) == 0xFF) {
                throw new BusinessException("A0502", "目标 MySQL 拒绝握手：" + parseMysqlErrMessage(greeting.payload));
            }
            HandshakeGreeting parsedGreeting = parseHandshakeV10(greeting.payload);
            ctx.serverVersion = parsedGreeting.serverVersion;

            // Step 2: 客户端 HandshakeResponse41（支持 mysql_native_password / caching_sha2_password）
            String pluginName = parsedGreeting.authPluginName.isEmpty()
                    ? "mysql_native_password"
                    : parsedGreeting.authPluginName;
            byte[] authResp = computeAuthResponse(pluginName, password != null ? password : "", parsedGreeting.scramble);
            byte[] handshakeRespPayload = buildHandshakeResponse41(
                    parsedGreeting.serverCapabilities,
                    username != null ? username : "",
                    authResp,
                    pluginName);
            writeMysqlPacket(out, (greeting.sequenceId + 1) & 0xFF, handshakeRespPayload);

            // Step 3: 读取认证响应（处理 OK / ERR / AuthMoreData fast_auth / AuthSwitchRequest）
            completeAuthentication(in, out, password != null ? password : "", pluginName);

            // Step 4: 协商 Binlog Checksum 能力（兼容 MySQL 5.6+/8.0 默认 CRC32 校验）
            tryNegotiateBinlogChecksum(in, out);

            // Step 5: 发送 COM_BINLOG_DUMP (0x12) + BINLOG_DUMP_NON_BLOCK (0x0001)
            int slaveServerId = 600_000 + Math.abs((host + ":" + port + ":" + System.nanoTime()).hashCode() % 300_000);
            byte[] dumpPayload = buildComBinlogDumpPacket(effectiveStartPos, BINLOG_DUMP_NON_BLOCK, slaveServerId, binlogFile.trim());
            writeMysqlPacket(out, 0, dumpPayload);

            // Step 6: 有界流式读取 Binlog 事件帧
            while (ctx.events.size() < boundedEvents) {
                long remaining = deadlineMs - System.currentTimeMillis();
                if (remaining <= 0) {
                    if (ctx.warning.isEmpty()) {
                        ctx.warning = "已达到二进制流拉取时间上限（" + boundedTimeoutMs + " ms），已返回当前解码事件";
                    }
                    break;
                }
                socket.setSoTimeout((int) Math.max(150L, Math.min(remaining, 2000L)));
                MysqlWirePacket pkt;
                try {
                    pkt = readMysqlPacket(in);
                } catch (SocketTimeoutException timeoutEx) {
                    if (System.currentTimeMillis() >= deadlineMs || !ctx.events.isEmpty()) {
                        break;
                    }
                    continue;
                } catch (EOFException eofEx) {
                    break;
                }
                if (pkt == null || pkt.payload.length == 0) {
                    break;
                }
                int headerByte = pkt.payload[0] & 0xFF;
                if (headerByte == 0xFE && pkt.payload.length < 9) {
                    // EOF_Packet：BINLOG_DUMP_NON_BLOCK 已拉取至文件末尾
                    break;
                }
                if (headerByte == 0xFF) {
                    ctx.warning = "MySQL 二进制流中断：" + parseMysqlErrMessage(pkt.payload);
                    break;
                }
                if (headerByte != 0x00) {
                    ctx.skippedEvents++;
                    continue;
                }
                int frameLen = pkt.payload.length - 1;
                if (frameLen < COMMON_HEADER_LEN) {
                    ctx.skippedEvents++;
                    continue;
                }
                long nextLogPos = readUInt32LE(pkt.payload, 1 + 13);
                DecodedBinlogEvent decoded = decodeSingleEventFrame(
                        pkt.payload, 1, frameLen, ctx, filterDb, filterTable, safeOverrideCols);
                if (endPosition != null && endPosition > 0 && decoded != null
                        && decoded.eventType() != EVENT_FORMAT_DESCRIPTION
                        && decoded.eventType() != EVENT_ROTATE
                        && nextLogPos > endPosition) {
                    break;
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("A0502", "直连 MySQL 二进制 Binlog 复制协议失败：" + ex.getMessage());
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }

        return new BinlogDecodeResult(
                ctx.serverVersion,
                ctx.binlogVersion,
                ctx.checksumEnabled,
                Collections.unmodifiableList(ctx.events),
                Collections.unmodifiableList(ctx.rowChanges),
                Collections.unmodifiableMap(ctx.tableMaps),
                ctx.skippedEvents,
                ctx.warning);
    }

    // =========================================================================
    // 3. 单帧 Binlog v4 事件解码核心
    // =========================================================================

    static DecodedBinlogEvent decodeSingleEventFrame(byte[] buf,
                                                     int start,
                                                     int eventLen,
                                                     StreamDecodeContext ctx,
                                                     String filterDb,
                                                     String filterTable,
                                                     List<String> overrideColumnNames) {
        if (eventLen < COMMON_HEADER_LEN || start + eventLen > buf.length) {
            ctx.skippedEvents++;
            return null;
        }
        long timestamp = readUInt32LE(buf, start);
        int eventType = buf[start + 4] & 0xFF;
        long serverId = readUInt32LE(buf, start + 5);
        long declaredLen = readUInt32LE(buf, start + 9);
        long nextPosition = readUInt32LE(buf, start + 13);
        int flags = readUInt16LE(buf, start + 17);

        int bodyStart = start + COMMON_HEADER_LEN;
        int frameEnd = start + eventLen;
        int payloadEnd = frameEnd;

        if (eventType == EVENT_FORMAT_DESCRIPTION) {
            decodeFormatDescriptionEvent(buf, start, bodyStart, frameEnd, ctx);
            DecodedBinlogEvent ev = new DecodedBinlogEvent(
                    timestamp, eventType, eventTypeName(eventType), serverId,
                    declaredLen, nextPosition, flags, "", "", null, "", Collections.emptyList());
            ctx.events.add(ev);
            return ev;
        }

        // 若已通过 FDE 识别启用 CRC32 校验，则剥离末尾 4 字节校验和
        if (ctx.checksumEnabled && payloadEnd - bodyStart >= 4) {
            payloadEnd -= 4;
        }

        switch (eventType) {
            case EVENT_QUERY -> {
                QueryParsed qp = decodeQueryEvent(buf, bodyStart, payloadEnd);
                DecodedBinlogEvent ev = new DecodedBinlogEvent(
                        timestamp, eventType, eventTypeName(eventType), serverId,
                        declaredLen, nextPosition, flags, qp.schema, "", null, qp.query, Collections.emptyList());
                ctx.events.add(ev);
                return ev;
            }
            case EVENT_ROTATE -> {
                String nextLog = decodeRotateEventFile(buf, bodyStart, payloadEnd);
                DecodedBinlogEvent ev = new DecodedBinlogEvent(
                        timestamp, eventType, eventTypeName(eventType), serverId,
                        declaredLen, nextPosition, flags, "", "", null, nextLog, Collections.emptyList());
                ctx.events.add(ev);
                return ev;
            }
            case EVENT_XID -> {
                long xid = (payloadEnd - bodyStart >= 8) ? readInt64LE(buf, bodyStart) : 0L;
                DecodedBinlogEvent ev = new DecodedBinlogEvent(
                        timestamp, eventType, eventTypeName(eventType), serverId,
                        declaredLen, nextPosition, flags, "", "", null, "COMMIT /* xid=" + xid + " */", Collections.emptyList());
                ctx.events.add(ev);
                return ev;
            }
            case EVENT_TABLE_MAP -> {
                TableMapMeta meta = decodeTableMapEvent(buf, bodyStart, payloadEnd, ctx);
                if (meta != null) {
                    ctx.tableMaps.put(meta.tableId(), meta);
                    DecodedBinlogEvent ev = new DecodedBinlogEvent(
                            timestamp, eventType, eventTypeName(eventType), serverId,
                            declaredLen, nextPosition, flags, meta.schemaName(), meta.tableName(),
                            meta.tableId(), "", Collections.emptyList());
                    ctx.events.add(ev);
                    return ev;
                }
                ctx.skippedEvents++;
                return null;
            }
            case EVENT_WRITE_ROWS_V1, EVENT_WRITE_ROWS_V2,
                 EVENT_UPDATE_ROWS_V1, EVENT_UPDATE_ROWS_V2,
                 EVENT_DELETE_ROWS_V1, EVENT_DELETE_ROWS_V2 -> {
                DecodedBinlogEvent ev = decodeRowsEvent(
                        buf, bodyStart, payloadEnd, eventType, timestamp, serverId,
                        declaredLen, nextPosition, flags, ctx, filterDb, filterTable, overrideColumnNames);
                if (ev != null) {
                    ctx.events.add(ev);
                    ctx.rowChanges.addAll(ev.rowChanges());
                } else {
                    ctx.skippedEvents++;
                }
                return ev;
            }
            default -> {
                DecodedBinlogEvent ev = new DecodedBinlogEvent(
                        timestamp, eventType, eventTypeName(eventType), serverId,
                        declaredLen, nextPosition, flags, "", "", null, "", Collections.emptyList());
                ctx.events.add(ev);
                return ev;
            }
        }
    }

    private static void decodeFormatDescriptionEvent(byte[] buf, int frameStart, int bodyStart, int frameEnd, StreamDecodeContext ctx) {
        if (frameEnd - bodyStart < 2 + 50 + 4 + 1) {
            return;
        }
        int pos = bodyStart;
        ctx.binlogVersion = readUInt16LE(buf, pos);
        pos += 2;
        ctx.serverVersion = readFixedNullTrimmedString(buf, pos, 50);
        pos += 50;
        // create_timestamp (4B)
        pos += 4;
        ctx.headerLength = buf[pos++] & 0xFF;

        // 精确检测 MySQL 5.6.1+ CRC32 校验和尾（1 字节算法标志 + 4 字节 CRC32）
        int postHeaderEnd = frameEnd;
        boolean detectedCrc = false;
        if (frameEnd - pos >= 5) {
            int algByte = buf[frameEnd - 5] & 0xFF;
            if (algByte == 1) {
                CRC32 crc32 = new CRC32();
                crc32.update(buf, frameStart, (frameEnd - frameStart) - 4);
                long computed = crc32.getValue() & 0xFFFFFFFFL;
                long stored = readUInt32LE(buf, frameEnd - 4);
                if (computed == stored) {
                    detectedCrc = true;
                    postHeaderEnd = frameEnd - 5;
                }
            } else if (algByte == 0 && isMysql561OrNewer(ctx.serverVersion)) {
                // 明确声明 checksum=NONE（仍然携带 1B alg + 4B 尾或仅 1B alg）
                CRC32 crc32 = new CRC32();
                crc32.update(buf, frameStart, (frameEnd - frameStart) - 4);
                long stored = readUInt32LE(buf, frameEnd - 4);
                if ((crc32.getValue() & 0xFFFFFFFFL) == stored) {
                    postHeaderEnd = frameEnd - 5;
                }
            }
        }
        ctx.checksumEnabled = detectedCrc;
        int len = Math.max(0, postHeaderEnd - pos);
        ctx.postHeaderLengths = Arrays.copyOfRange(buf, pos, pos + len);
    }

    private static boolean isMysql561OrNewer(String version) {
        if (version == null || version.isBlank()) return false;
        Matcher m = Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)").matcher(version.trim());
        if (!m.find()) return false;
        int major = Integer.parseInt(m.group(1));
        int minor = Integer.parseInt(m.group(2));
        int patch = Integer.parseInt(m.group(3));
        return major > 5 || (major == 5 && (minor > 6 || (minor == 6 && patch >= 1)));
    }

    private record QueryParsed(String schema, String query) {
    }

    private static QueryParsed decodeQueryEvent(byte[] buf, int pos, int end) {
        // Post-header: threadId(4) + execTime(4) + schemaLen(1) + errorCode(2) + statusVarsLen(2) = 13 bytes
        if (end - pos < 13) {
            return new QueryParsed("", "");
        }
        int schemaLen = buf[pos + 8] & 0xFF;
        int statusVarsLen = readUInt16LE(buf, pos + 11);
        int cursor = pos + 13 + statusVarsLen;
        if (cursor + schemaLen > end) {
            return new QueryParsed("", "");
        }
        String schema = new String(buf, cursor, schemaLen, StandardCharsets.UTF_8);
        cursor += schemaLen;
        if (cursor < end && buf[cursor] == 0) {
            cursor++;
        }
        String query = cursor < end ? new String(buf, cursor, end - cursor, StandardCharsets.UTF_8) : "";
        return new QueryParsed(schema, query);
    }

    private static String decodeRotateEventFile(byte[] buf, int pos, int end) {
        if (end - pos < 8) return "";
        return new String(buf, pos + 8, end - (pos + 8), StandardCharsets.UTF_8);
    }

    private static TableMapMeta decodeTableMapEvent(byte[] buf, int pos, int end, StreamDecodeContext ctx) {
        int tableIdLen = getPostHeaderLength(ctx, EVENT_TABLE_MAP, 8) == 6 ? 4 : 6;
        if (end - pos < tableIdLen + 2) {
            return null;
        }
        int cursor = pos;
        long tableId = readUIntLE(buf, cursor, tableIdLen);
        cursor += tableIdLen;
        // flags (2B)
        cursor += 2;

        if (cursor >= end) return null;
        int schemaLen = buf[cursor++] & 0xFF;
        if (cursor + schemaLen + 1 > end) return null;
        String schemaName = new String(buf, cursor, schemaLen, StandardCharsets.UTF_8);
        cursor += schemaLen + 1; // +1 NUL

        if (cursor >= end) return null;
        int tableLen = buf[cursor++] & 0xFF;
        if (cursor + tableLen + 1 > end) return null;
        String tableName = new String(buf, cursor, tableLen, StandardCharsets.UTF_8);
        cursor += tableLen + 1; // +1 NUL

        PackedInt colCountPacked = readPackedInt(buf, cursor, end);
        int colCount = (int) colCountPacked.value;
        cursor = colCountPacked.nextOffset;
        if (colCount < 0 || colCount > 4096 || cursor + colCount > end) {
            return null;
        }

        int[] columnTypes = new int[colCount];
        for (int i = 0; i < colCount; i++) {
            columnTypes[i] = buf[cursor++] & 0xFF;
        }

        PackedInt metaLenPacked = readPackedInt(buf, cursor, end);
        int metaByteLen = (int) metaLenPacked.value;
        cursor = metaLenPacked.nextOffset;
        int metaEnd = Math.min(end, cursor + Math.max(0, metaByteLen));
        int[] columnMeta = new int[colCount];
        int mCursor = cursor;

        for (int i = 0; i < colCount && mCursor < metaEnd; i++) {
            int type = columnTypes[i];
            switch (type) {
                case MYSQL_TYPE_FLOAT, MYSQL_TYPE_DOUBLE,
                     MYSQL_TYPE_TINY_BLOB, MYSQL_TYPE_MEDIUM_BLOB, MYSQL_TYPE_LONG_BLOB, MYSQL_TYPE_BLOB,
                     MYSQL_TYPE_JSON, MYSQL_TYPE_GEOMETRY,
                     MYSQL_TYPE_TIMESTAMP2, MYSQL_TYPE_DATETIME2, MYSQL_TYPE_TIME2 -> {
                    columnMeta[i] = buf[mCursor++] & 0xFF;
                }
                case MYSQL_TYPE_VARCHAR, MYSQL_TYPE_VAR_STRING, MYSQL_TYPE_BIT -> {
                    if (mCursor + 2 <= metaEnd) {
                        columnMeta[i] = readUInt16LE(buf, mCursor);
                        mCursor += 2;
                    }
                }
                case MYSQL_TYPE_NEWDECIMAL, MYSQL_TYPE_STRING, MYSQL_TYPE_ENUM, MYSQL_TYPE_SET -> {
                    if (mCursor + 2 <= metaEnd) {
                        // Big-Endian 2 字节（NEWDECIMAL: byte0=precision, byte1=scale；STRING: byte0=realType/hiLen, byte1=loLen）
                        columnMeta[i] = ((buf[mCursor] & 0xFF) << 8) | (buf[mCursor + 1] & 0xFF);
                        mCursor += 2;
                    }
                }
                default -> columnMeta[i] = 0;
            }
        }
        cursor = metaEnd;

        int nullBitmapLen = (colCount + 7) / 8;
        byte[] nullBitmap = new byte[nullBitmapLen];
        if (cursor + nullBitmapLen <= end) {
            System.arraycopy(buf, cursor, nullBitmap, 0, nullBitmapLen);
            cursor += nullBitmapLen;
        }

        // 可选解析 MySQL 8.0+ TABLE_MAP 可选元数据（SIGNEDNESS=1, COLUMN_NAME=11）
        List<String> optionalNames = new ArrayList<>();
        boolean[] unsignedFlags = new boolean[colCount];
        parseOptionalTableMapMetadata(buf, cursor, end, columnTypes, optionalNames, unsignedFlags);

        return new TableMapMeta(tableId, schemaName, tableName, columnTypes, columnMeta,
                nullBitmap, Collections.unmodifiableList(optionalNames), unsignedFlags);
    }

    private static void parseOptionalTableMapMetadata(byte[] buf,
                                                      int start,
                                                      int end,
                                                      int[] columnTypes,
                                                      List<String> outColumnNames,
                                                      boolean[] outUnsignedFlags) {
        int pos = start;
        try {
            while (pos + 2 <= end) {
                int fieldType = buf[pos++] & 0xFF;
                PackedInt lenP = readPackedInt(buf, pos, end);
                int fieldLen = (int) lenP.value;
                pos = lenP.nextOffset;
                if (fieldLen < 0 || pos + fieldLen > end) {
                    break;
                }
                int fieldEnd = pos + fieldLen;
                if (fieldType == 1) {
                    // SIGNEDNESS：按数值列顺序 MSB 优先编码
                    int bitPos = 0;
                    for (int i = 0; i < columnTypes.length; i++) {
                        if (isNumericSignednessType(columnTypes[i])) {
                            int byteIdx = pos + (bitPos / 8);
                            int mask = 0x80 >>> (bitPos % 8);
                            if (byteIdx < fieldEnd && (buf[byteIdx] & mask) != 0) {
                                outUnsignedFlags[i] = true;
                            }
                            bitPos++;
                        }
                    }
                } else if (fieldType == 11) {
                    // COLUMN_NAME：依次为长度编码的 UTF-8 列名
                    int cPos = pos;
                    while (cPos < fieldEnd && outColumnNames.size() < columnTypes.length) {
                        PackedInt nameLenP = readPackedInt(buf, cPos, fieldEnd);
                        int nLen = (int) nameLenP.value;
                        cPos = nameLenP.nextOffset;
                        if (nLen < 0 || cPos + nLen > fieldEnd) break;
                        outColumnNames.add(new String(buf, cPos, nLen, StandardCharsets.UTF_8));
                        cPos += nLen;
                    }
                }
                pos = fieldEnd;
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean isNumericSignednessType(int type) {
        return type == MYSQL_TYPE_TINY || type == MYSQL_TYPE_SHORT || type == MYSQL_TYPE_INT24
                || type == MYSQL_TYPE_LONG || type == MYSQL_TYPE_LONGLONG
                || type == MYSQL_TYPE_FLOAT || type == MYSQL_TYPE_DOUBLE
                || type == MYSQL_TYPE_NEWDECIMAL || type == MYSQL_TYPE_DECIMAL;
    }

    private static DecodedBinlogEvent decodeRowsEvent(byte[] buf,
                                                      int pos,
                                                      int end,
                                                      int eventType,
                                                      long timestamp,
                                                      long serverId,
                                                      long declaredLen,
                                                      long nextPosition,
                                                      int flags,
                                                      StreamDecodeContext ctx,
                                                      String filterDb,
                                                      String filterTable,
                                                      List<String> overrideColumnNames) {
        boolean isV2 = (eventType == EVENT_WRITE_ROWS_V2 || eventType == EVENT_UPDATE_ROWS_V2 || eventType == EVENT_DELETE_ROWS_V2);
        boolean isUpdate = (eventType == EVENT_UPDATE_ROWS_V1 || eventType == EVENT_UPDATE_ROWS_V2);
        boolean isWrite = (eventType == EVENT_WRITE_ROWS_V1 || eventType == EVENT_WRITE_ROWS_V2);
        String opType = isWrite ? "INSERT" : (isUpdate ? "UPDATE" : "DELETE");

        int tableIdLen = getPostHeaderLength(ctx, eventType, isV2 ? 10 : 8) == 6 ? 4 : 6;
        if (end - pos < tableIdLen + 2) {
            return null;
        }
        int cursor = pos;
        long tableId = readUIntLE(buf, cursor, tableIdLen);
        cursor += tableIdLen;
        // row event flags (2B)
        cursor += 2;
        if (isV2) {
            if (cursor + 2 > end) return null;
            int extraDataLen = readUInt16LE(buf, cursor);
            cursor += Math.max(2, extraDataLen);
            if (cursor > end) return null;
        }

        TableMapMeta tableMeta = ctx.tableMaps.get(tableId);
        if (tableMeta == null) {
            return new DecodedBinlogEvent(
                    timestamp, eventType, eventTypeName(eventType), serverId,
                    declaredLen, nextPosition, flags, "", "", tableId, "", Collections.emptyList());
        }

        PackedInt colCountPacked = readPackedInt(buf, cursor, end);
        int colCount = (int) colCountPacked.value;
        cursor = colCountPacked.nextOffset;
        int bitmapBytes = (colCount + 7) / 8;
        if (cursor + bitmapBytes > end) {
            return null;
        }
        byte[] colsPresent1 = Arrays.copyOfRange(buf, cursor, cursor + bitmapBytes);
        cursor += bitmapBytes;

        byte[] colsPresent2 = null;
        if (isUpdate) {
            if (cursor + bitmapBytes > end) return null;
            colsPresent2 = Arrays.copyOfRange(buf, cursor, cursor + bitmapBytes);
            cursor += bitmapBytes;
        }

        boolean matchesTarget = matchesFilter(tableMeta.schemaName(), tableMeta.tableName(), filterDb, filterTable);
        List<DecodedRowChange> rows = new ArrayList<>();

        if (matchesTarget) {
            while (cursor < end) {
                RowDecodeOut row1 = decodeRowImage(buf, cursor, end, tableMeta, colsPresent1, colCount, overrideColumnNames);
                if (row1 == null || row1.nextOffset <= cursor) {
                    break;
                }
                cursor = row1.nextOffset;

                if (isUpdate) {
                    if (cursor >= end) break;
                    RowDecodeOut row2 = decodeRowImage(buf, cursor, end, tableMeta, colsPresent2, colCount, overrideColumnNames);
                    if (row2 == null || row2.nextOffset <= cursor) {
                        break;
                    }
                    cursor = row2.nextOffset;
                    rows.add(new DecodedRowChange(
                            opType, tableMeta.schemaName(), tableMeta.tableName(),
                            tableId, timestamp, nextPosition, row1.values, row2.values));
                } else if (isWrite) {
                    rows.add(new DecodedRowChange(
                            opType, tableMeta.schemaName(), tableMeta.tableName(),
                            tableId, timestamp, nextPosition, new LinkedHashMap<>(), row1.values));
                } else {
                    rows.add(new DecodedRowChange(
                            opType, tableMeta.schemaName(), tableMeta.tableName(),
                            tableId, timestamp, nextPosition, row1.values, new LinkedHashMap<>()));
                }
            }
        }

        return new DecodedBinlogEvent(
                timestamp, eventType, eventTypeName(eventType), serverId,
                declaredLen, nextPosition, flags, tableMeta.schemaName(), tableMeta.tableName(),
                tableId, "", Collections.unmodifiableList(rows));
    }

    private record RowDecodeOut(LinkedHashMap<String, Object> values, int nextOffset) {
    }

    private static RowDecodeOut decodeRowImage(byte[] buf,
                                               int pos,
                                               int end,
                                               TableMapMeta meta,
                                               byte[] colsPresentBitmap,
                                               int colCount,
                                               List<String> overrideColumnNames) {
        int presentCount = countSetBits(colsPresentBitmap, colCount);
        int nullBitmapLen = (presentCount + 7) / 8;
        if (pos + nullBitmapLen > end) {
            return null;
        }
        byte[] nullBitmap = Arrays.copyOfRange(buf, pos, pos + nullBitmapLen);
        int cursor = pos + nullBitmapLen;

        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        int presentIdx = 0;
        int limitCols = Math.min(colCount, meta.columnTypes().length);

        for (int colIdx = 0; colIdx < limitCols; colIdx++) {
            if (!isBitSet(colsPresentBitmap, colIdx)) {
                continue;
            }
            String colName = resolveColumnName(colIdx, meta, overrideColumnNames);
            boolean isNull = isBitSet(nullBitmap, presentIdx);
            presentIdx++;
            if (isNull) {
                row.put(colName, null);
                continue;
            }

            int colType = meta.columnTypes()[colIdx];
            int colMeta = colIdx < meta.columnMetadata().length ? meta.columnMetadata()[colIdx] : 0;
            boolean unsigned = colIdx < meta.unsignedFlags().length && meta.unsignedFlags()[colIdx];

            DecodedValue dv = decodeColumnValue(buf, cursor, end, colType, colMeta, unsigned);
            if (dv == null) {
                return null;
            }
            row.put(colName, dv.value);
            cursor = dv.nextOffset;
        }
        return new RowDecodeOut(row, cursor);
    }

    private record DecodedValue(Object value, int nextOffset) {
    }

    static DecodedValue decodeColumnValue(byte[] buf, int pos, int end, int colType, int meta, boolean unsigned) {
        switch (colType) {
            case MYSQL_TYPE_TINY -> {
                if (pos + 1 > end) return null;
                int v = unsigned ? (buf[pos] & 0xFF) : buf[pos];
                return new DecodedValue(v, pos + 1);
            }
            case MYSQL_TYPE_SHORT -> {
                if (pos + 2 > end) return null;
                int u = readUInt16LE(buf, pos);
                int v = unsigned ? u : (short) u;
                return new DecodedValue(v, pos + 2);
            }
            case MYSQL_TYPE_INT24 -> {
                if (pos + 3 > end) return null;
                int v = (buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8) | ((buf[pos + 2] & 0xFF) << 16);
                if (!unsigned && (v & 0x800000) != 0) {
                    v |= 0xFF000000;
                }
                return new DecodedValue(v, pos + 3);
            }
            case MYSQL_TYPE_LONG -> {
                if (pos + 4 > end) return null;
                long u = readUInt32LE(buf, pos);
                if (unsigned) {
                    return new DecodedValue(Long.valueOf(u), pos + 4);
                }
                return new DecodedValue(Integer.valueOf((int) u), pos + 4);
            }
            case MYSQL_TYPE_LONGLONG -> {
                if (pos + 8 > end) return null;
                long raw = readInt64LE(buf, pos);
                if (unsigned && raw < 0) {
                    byte[] be = new byte[9];
                    for (int i = 0; i < 8; i++) {
                        be[8 - i] = buf[pos + i];
                    }
                    return new DecodedValue(new BigInteger(be), pos + 8);
                }
                return new DecodedValue(raw, pos + 8);
            }
            case MYSQL_TYPE_FLOAT -> {
                if (pos + 4 > end) return null;
                int bits = (int) readUInt32LE(buf, pos);
                return new DecodedValue(Float.intBitsToFloat(bits), pos + 4);
            }
            case MYSQL_TYPE_DOUBLE -> {
                if (pos + 8 > end) return null;
                long bits = readInt64LE(buf, pos);
                return new DecodedValue(Double.longBitsToDouble(bits), pos + 8);
            }
            case MYSQL_TYPE_YEAR -> {
                if (pos + 1 > end) return null;
                int y = buf[pos] & 0xFF;
                return new DecodedValue(y == 0 ? 0 : 1900 + y, pos + 1);
            }
            case MYSQL_TYPE_VARCHAR, MYSQL_TYPE_VAR_STRING -> {
                int lenBytes = meta < 256 ? 1 : 2;
                if (pos + lenBytes > end) return null;
                int strLen = lenBytes == 1 ? (buf[pos] & 0xFF) : readUInt16LE(buf, pos);
                int dataStart = pos + lenBytes;
                if (dataStart + strLen > end) return null;
                String str = new String(buf, dataStart, strLen, StandardCharsets.UTF_8);
                return new DecodedValue(str, dataStart + strLen);
            }
            case MYSQL_TYPE_STRING -> {
                int byte0 = (meta >> 8) & 0xFF;
                int byte1 = meta & 0xFF;
                int realType;
                int maxLen;
                if ((byte0 & 0x30) != 0x30) {
                    realType = byte0 | 0x30;
                    maxLen = byte1 | (((byte0 & 0x30) ^ 0x30) << 4);
                } else {
                    realType = byte0;
                    maxLen = byte1;
                }
                if (realType == MYSQL_TYPE_ENUM) {
                    int bytes = Math.max(1, Math.min(maxLen, 2));
                    if (pos + bytes > end) return null;
                    long enumVal = readUIntLE(buf, pos, bytes);
                    return new DecodedValue(enumVal, pos + bytes);
                }
                if (realType == MYSQL_TYPE_SET) {
                    int bytes = Math.max(1, Math.min(maxLen, 8));
                    if (pos + bytes > end) return null;
                    long setBits = readUIntLE(buf, pos, bytes);
                    return new DecodedValue(setBits, pos + bytes);
                }
                int lenBytes = maxLen < 256 ? 1 : 2;
                if (pos + lenBytes > end) return null;
                int strLen = lenBytes == 1 ? (buf[pos] & 0xFF) : readUInt16LE(buf, pos);
                int dataStart = pos + lenBytes;
                if (dataStart + strLen > end) return null;
                return new DecodedValue(new String(buf, dataStart, strLen, StandardCharsets.UTF_8), dataStart + strLen);
            }
            case MYSQL_TYPE_ENUM -> {
                int bytes = Math.max(1, Math.min(meta & 0xFF, 2));
                if (pos + bytes > end) return null;
                return new DecodedValue(readUIntLE(buf, pos, bytes), pos + bytes);
            }
            case MYSQL_TYPE_SET -> {
                int bytes = Math.max(1, Math.min(meta & 0xFF, 8));
                if (pos + bytes > end) return null;
                return new DecodedValue(readUIntLE(buf, pos, bytes), pos + bytes);
            }
            case MYSQL_TYPE_NEWDECIMAL -> {
                int precision = (meta >> 8) & 0xFF;
                int scale = meta & 0xFF;
                return decodeNewDecimal(buf, pos, end, precision, scale);
            }
            case MYSQL_TYPE_DATE -> {
                if (pos + 3 > end) return null;
                int val = (buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8) | ((buf[pos + 2] & 0xFF) << 16);
                int day = val & 0x1F;
                int month = (val >> 5) & 0x0F;
                int year = val >> 9;
                String formatted = String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day);
                return new DecodedValue(formatted, pos + 3);
            }
            case MYSQL_TYPE_DATETIME2 -> {
                int fsp = Math.max(0, Math.min(meta, 6));
                int fracBytes = (fsp + 1) / 2;
                if (pos + 5 + fracBytes > end) return null;
                long raw5 = readUIntBE(buf, pos, 5);
                long packed = raw5 - DATETIME2_OFFSET;
                long ymd = packed >>> 17;
                long ym = ymd >>> 5;
                long year = ym / 13L;
                long month = ym % 13L;
                long day = ymd & 0x1FL;
                long hms = packed & 0x1FFFFL;
                long hour = (hms >>> 12) & 0x1FL;
                long minute = (hms >>> 6) & 0x3FL;
                long second = hms & 0x3FL;
                String base = String.format(Locale.ROOT, "%04d-%02d-%02d %02d:%02d:%02d",
                        year, month, day, hour, minute, second);
                if (fsp > 0) {
                    int usec = decodeFractionalMicroseconds(buf, pos + 5, fsp);
                    base += "." + String.format(Locale.ROOT, "%06d", Math.abs(usec)).substring(0, fsp);
                }
                return new DecodedValue(base, pos + 5 + fracBytes);
            }
            case MYSQL_TYPE_TIMESTAMP2 -> {
                int fsp = Math.max(0, Math.min(meta, 6));
                int fracBytes = (fsp + 1) / 2;
                if (pos + 4 + fracBytes > end) return null;
                long epochSec = readUIntBE(buf, pos, 4);
                String base = epochSec == 0L
                        ? "0000-00-00 00:00:00"
                        : UTC_TS_FMT.format(Instant.ofEpochSecond(epochSec));
                if (fsp > 0) {
                    int usec = decodeFractionalMicroseconds(buf, pos + 4, fsp);
                    base += "." + String.format(Locale.ROOT, "%06d", Math.abs(usec)).substring(0, fsp);
                }
                return new DecodedValue(base, pos + 4 + fracBytes);
            }
            case MYSQL_TYPE_TIME2 -> {
                int fsp = Math.max(0, Math.min(meta, 6));
                int fracBytes = (fsp + 1) / 2;
                if (pos + 3 + fracBytes > end) return null;
                int raw3 = (int) readUIntBE(buf, pos, 3);
                long signed = raw3 - TIME2_OFFSET;
                boolean neg = signed < 0;
                long absVal = Math.abs(signed);
                long hour = (absVal >>> 12) & 0x3FFL;
                long minute = (absVal >>> 6) & 0x3FL;
                long second = absVal & 0x3FL;
                String base = String.format(Locale.ROOT, "%s%02d:%02d:%02d", neg ? "-" : "", hour, minute, second);
                if (fsp > 0) {
                    int usec = decodeFractionalMicroseconds(buf, pos + 3, fsp);
                    base += "." + String.format(Locale.ROOT, "%06d", Math.abs(usec)).substring(0, fsp);
                }
                return new DecodedValue(base, pos + 3 + fracBytes);
            }
            case MYSQL_TYPE_TIMESTAMP -> {
                if (pos + 4 > end) return null;
                long epochSec = readUInt32LE(buf, pos);
                String base = epochSec == 0L ? "0000-00-00 00:00:00" : UTC_TS_FMT.format(Instant.ofEpochSecond(epochSec));
                return new DecodedValue(base, pos + 4);
            }
            case MYSQL_TYPE_DATETIME -> {
                if (pos + 8 > end) return null;
                long v = readInt64LE(buf, pos);
                long d = v / 1000000L;
                long t = v % 1000000L;
                String formatted = String.format(Locale.ROOT, "%04d-%02d-%02d %02d:%02d:%02d",
                        d / 10000L, (d % 10000L) / 100L, d % 100L, t / 10000L, (t % 10000L) / 100L, t % 100L);
                return new DecodedValue(formatted, pos + 8);
            }
            case MYSQL_TYPE_TINY_BLOB, MYSQL_TYPE_MEDIUM_BLOB, MYSQL_TYPE_LONG_BLOB, MYSQL_TYPE_BLOB,
                 MYSQL_TYPE_JSON, MYSQL_TYPE_GEOMETRY -> {
                int packLen = Math.max(1, Math.min(meta > 0 ? meta : 2, 4));
                if (pos + packLen > end) return null;
                int blobLen = (int) readUIntLE(buf, pos, packLen);
                int dataStart = pos + packLen;
                if (blobLen < 0 || dataStart + blobLen > end) return null;
                byte[] bytes = Arrays.copyOfRange(buf, dataStart, dataStart + blobLen);
                Object val = decodeBlobOrText(bytes, colType);
                return new DecodedValue(val, dataStart + blobLen);
            }
            case MYSQL_TYPE_BIT -> {
                int nBits = ((meta >> 8) * 8) + (meta & 0xFF);
                int nBytes = (nBits + 7) / 8;
                if (pos + nBytes > end) return null;
                if (nBytes <= 8) {
                    return new DecodedValue(readUIntBE(buf, pos, nBytes), pos + nBytes);
                }
                return new DecodedValue(Arrays.copyOfRange(buf, pos, pos + nBytes), pos + nBytes);
            }
            default -> {
                return null;
            }
        }
    }

    private static DecodedValue decodeNewDecimal(byte[] buf, int pos, int end, int precision, int scale) {
        if (precision <= 0 || scale < 0 || scale > precision) {
            return null;
        }
        int intg = precision - scale;
        int intg0 = intg / 9;
        int frac0 = scale / 9;
        int intg0x = intg - intg0 * 9;
        int frac0x = scale - frac0 * 9;
        int binSize = intg0 * 4 + NEWDECIMAL_COMPRESSED_BYTES[intg0x]
                + frac0 * 4 + NEWDECIMAL_COMPRESSED_BYTES[frac0x];
        if (binSize <= 0 || pos + binSize > end) {
            return null;
        }
        byte[] copy = Arrays.copyOfRange(buf, pos, pos + binSize);
        boolean positive = (copy[0] & 0x80) != 0;
        copy[0] ^= (byte) 0x80;
        if (!positive) {
            for (int i = 0; i < copy.length; i++) {
                copy[i] ^= (byte) 0xFF;
            }
        }

        int cursor = 0;
        StringBuilder intBuilder = new StringBuilder();
        if (intg0x > 0) {
            int sz = NEWDECIMAL_COMPRESSED_BYTES[intg0x];
            long val = readUIntBE(copy, cursor, sz);
            cursor += sz;
            if (val != 0) {
                intBuilder.append(val);
            }
        }
        for (int i = 0; i < intg0; i++) {
            long val = readUIntBE(copy, cursor, 4);
            cursor += 4;
            if (intBuilder.isEmpty()) {
                if (val != 0) {
                    intBuilder.append(val);
                }
            } else {
                intBuilder.append(String.format(Locale.ROOT, "%09d", val));
            }
        }
        if (intBuilder.isEmpty()) {
            intBuilder.append('0');
        }

        StringBuilder full = new StringBuilder();
        if (!positive) {
            full.append('-');
        }
        full.append(intBuilder);

        if (scale > 0) {
            full.append('.');
            for (int i = 0; i < frac0; i++) {
                long val = readUIntBE(copy, cursor, 4);
                cursor += 4;
                full.append(String.format(Locale.ROOT, "%09d", val));
            }
            if (frac0x > 0) {
                int sz = NEWDECIMAL_COMPRESSED_BYTES[frac0x];
                long val = readUIntBE(copy, cursor, sz);
                full.append(String.format(Locale.ROOT, "%0" + frac0x + "d", val));
            }
        }
        return new DecodedValue(new BigDecimal(full.toString()), pos + binSize);
    }

    private static int decodeFractionalMicroseconds(byte[] buf, int pos, int fsp) {
        return switch (fsp) {
            case 1, 2 -> (buf[pos] & 0xFF) * 10_000;
            case 3, 4 -> (int) readUIntBE(buf, pos, 2) * 100;
            case 5, 6 -> (int) readUIntBE(buf, pos, 3);
            default -> 0;
        };
    }

    private static Object decodeBlobOrText(byte[] bytes, int colType) {
        if (colType == MYSQL_TYPE_GEOMETRY || colType == MYSQL_TYPE_JSON) {
            return bytes;
        }
        if (bytes.length == 0) {
            return "";
        }
        // 判断是否为合法可打印 UTF-8 文本（TEXT/MEDIUMTEXT/LONGTEXT），否则保留原始 byte[]（BLOB）
        for (byte b : bytes) {
            int u = b & 0xFF;
            if (u == 0x00 || (u < 0x20 && u != '\t' && u != '\r' && u != '\n')) {
                return bytes;
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ex) {
            return bytes;
        }
    }

    // =========================================================================
    // 4. 二进制解码结果 -> LIFO 逆向补偿 Undo SQL 转换（及文本/实时 Binlog 统一引擎）
    // =========================================================================

    public static Map<String, Object> buildUndoFromDecodedRows(BinlogDecodeResult decoded,
                                                               String filterDb,
                                                               String filterTable,
                                                               List<String> overrideColumnNames,
                                                               List<String> primaryKeyColumns,
                                                               String dialectName) {
        SqlDialect dialect = toSqlDialect(dialectName);
        List<String> safePkCols = sanitizeColumnNames(primaryKeyColumns);
        List<String> safeOverrideCols = sanitizeColumnNames(overrideColumnNames);
        List<DecodedRowChange> matched = new ArrayList<>();
        if (decoded != null && decoded.rowChanges() != null) {
            for (DecodedRowChange rc : decoded.rowChanges()) {
                if (matchesFilter(rc.schemaName(), rc.tableName(), filterDb, filterTable)) {
                    matched.add(rc);
                }
            }
        }

        // 逆序 LIFO 生成补偿 Undo SQL
        Collections.reverse(matched);
        List<Map<String, Object>> diffs = new ArrayList<>(matched.size());
        StringBuilder script = new StringBuilder();
        script.append("-- Pacer 二进制 ROW Binlog 协议解码逆向补偿脚本（按事务逆序生成，请审阅后通过工单执行）\n");

        int insertUndo = 0;
        int updateUndo = 0;
        int deleteUndo = 0;
        Set<String> affectedTables = new LinkedHashSet<>();

        int seq = 1;
        for (DecodedRowChange rc : matched) {
            String db = rc.schemaName() != null ? rc.schemaName() : "";
            String tbl = rc.tableName() != null ? rc.tableName() : "";
            LinkedHashMap<String, Object> beforeRow = remapColumnNamesIfNeeded(rc.beforeRow(), safeOverrideCols);
            LinkedHashMap<String, Object> afterRow = remapColumnNamesIfNeeded(rc.afterRow(), safeOverrideCols);
            String qualified = qualifyTable(db, tbl, dialect);
            affectedTables.add(db.isEmpty() ? tbl : (db + "." + tbl));

            String undoSql;
            List<String> changedCols = new ArrayList<>();
            if ("DELETE".equals(rc.operationType())) {
                undoSql = buildUndoInsertSql(qualified, beforeRow, dialect);
                insertUndo++;
                changedCols.addAll(beforeRow.keySet());
            } else if ("INSERT".equals(rc.operationType())) {
                undoSql = buildUndoDeleteSql(qualified, afterRow, safePkCols, dialect);
                deleteUndo++;
                changedCols.addAll(afterRow.keySet());
            } else {
                for (Map.Entry<String, Object> e : beforeRow.entrySet()) {
                    if (!Objects.equals(e.getValue(), afterRow.get(e.getKey()))) {
                        changedCols.add(e.getKey());
                    }
                }
                undoSql = buildUndoUpdateSql(qualified, beforeRow, afterRow, safePkCols, dialect);
                updateUndo++;
            }

            Map<String, Object> diff = buildDiffItem(seq++, rc.operationType(), db, tbl, beforeRow, afterRow, changedCols, undoSql);
            diff.put("tableId", rc.tableId());
            diff.put("eventTimestamp", rc.eventTimestamp());
            diff.put("endLogPos", rc.nextPosition());
            diffs.add(diff);
            script.append(undoSql).append('\n');
        }

        List<Map<String, Object>> eventSummaries = new ArrayList<>();
        if (decoded != null && decoded.events() != null) {
            for (DecodedBinlogEvent ev : decoded.events()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("timestamp", ev.timestamp());
                item.put("eventType", ev.eventTypeName());
                item.put("eventTypeCode", ev.eventType());
                item.put("serverId", ev.serverId());
                item.put("eventLength", ev.eventLength());
                item.put("endLogPos", ev.nextPosition());
                item.put("dbName", ev.schemaName());
                item.put("tableName", ev.tableName());
                item.put("tableId", ev.tableId());
                item.put("querySql", ev.querySql());
                item.put("rowChangeCount", ev.rowChanges().size());
                eventSummaries.add(item);
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalBinlogEvents", eventSummaries.size());
        summary.put("decodedRowEvents", diffs.size());
        summary.put("totalEvents", diffs.size());
        summary.put("insertUndoCount", insertUndo);
        summary.put("updateUndoCount", updateUndo);
        summary.put("deleteUndoCount", deleteUndo);
        summary.put("affectedTables", new ArrayList<>(affectedTables));
        if (decoded != null) {
            summary.put("skippedEvents", decoded.skippedEvents());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dialect", dialect.name().toLowerCase(Locale.ROOT));
        result.put("serverVersion", decoded != null ? decoded.serverVersion() : "");
        result.put("binlogVersion", decoded != null ? decoded.binlogVersion() : 4);
        result.put("checksumEnabled", decoded != null && decoded.checksumEnabled());
        result.put("events", eventSummaries);
        result.put("diffs", diffs);
        result.put("undoScript", script.toString());
        result.put("summary", summary);
        result.put("probeStatus", diffs.isEmpty() ? "NO_ROW_CHANGES" : "BINARY_ROW_DECODED");
        if (decoded != null && decoded.warning() != null && !decoded.warning().isEmpty()) {
            result.put("warning", decoded.warning());
        }
        return result;
    }

    /**
     * 纯函数解析 MySQL ROW 格式 Binlog 文本并生成逆向补偿 Undo SQL（自动倒序 LIFO、严格转义防注入）
     */
    public static Map<String, Object> parseRowBinlogToUndo(String binlogText,
                                                           String defaultDb,
                                                           String defaultTable,
                                                           List<String> overrideColumnNames,
                                                           String dialectName) {
        if (binlogText == null || binlogText.isBlank()) {
            throw new BusinessException("A0400", "Binlog 日志文本不能为空");
        }
        SqlDialect dialect = toSqlDialect(dialectName);
        List<String> safeOverrideCols = sanitizeColumnNames(overrideColumnNames);

        Pattern headerPattern = Pattern.compile(
                "^###\\s+(DELETE\\s+FROM|INSERT\\s+INTO|UPDATE)\\s+(?:`?([A-Za-z0-9_$]{1,64})`?\\.)?`?([A-Za-z0-9_$]{1,64})`?\\s*$",
                Pattern.CASE_INSENSITIVE);
        Pattern colValPattern = Pattern.compile("^###\\s+@(\\d+)=(.*)$");

        List<RawTextBinlogEvent> events = new ArrayList<>();
        RawTextBinlogEvent current = null;
        String section = "";

        String[] lines = binlogText.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (!line.startsWith("###")) {
                continue;
            }
            Matcher hm = headerPattern.matcher(line);
            if (hm.matches()) {
                if (current != null) {
                    events.add(current);
                }
                String opRaw = hm.group(1).toUpperCase(Locale.ROOT);
                String op = opRaw.startsWith("DELETE") ? "DELETE" : (opRaw.startsWith("INSERT") ? "INSERT" : "UPDATE");
                String db = hm.group(2) != null && !hm.group(2).isBlank()
                        ? EnterprisePowerOpsService.validateIdentifier(hm.group(2), "库名") : defaultDb;
                String tbl = EnterprisePowerOpsService.validateIdentifier(hm.group(3), "表名");
                current = new RawTextBinlogEvent(op, db != null ? db : "", tbl);
                section = "";
                continue;
            }
            if (current == null) {
                continue;
            }
            if (line.equalsIgnoreCase("### WHERE")) {
                section = "WHERE";
                continue;
            }
            if (line.equalsIgnoreCase("### SET")) {
                section = "SET";
                continue;
            }
            Matcher cm = colValPattern.matcher(line);
            if (cm.matches()) {
                int colIdx = Integer.parseInt(cm.group(1));
                String rawValExpr = cm.group(2).trim();
                ParsedBinlogValue parsed = parseBinlogColumnValue(rawValExpr, colIdx, safeOverrideCols);
                if ("WHERE".equals(section)) {
                    current.beforeCols.put(parsed.colName, parsed.value);
                } else if ("SET".equals(section)) {
                    current.afterCols.put(parsed.colName, parsed.value);
                }
            }
        }
        if (current != null) {
            events.add(current);
        }

        if (events.isEmpty()) {
            throw new BusinessException("A0400", "未在输入文本中识别到有效的 ROW 格式 Binlog 行变更事件（需包含 ### INSERT/UPDATE/DELETE 及 ### WHERE/SET 段）");
        }

        Collections.reverse(events);
        List<Map<String, Object>> diffs = new ArrayList<>(events.size());
        StringBuilder script = new StringBuilder();
        script.append("-- Pacer 时间点闪回逆向补偿脚本（按事件逆序生成，请审阅后通过工单执行）\n");

        int insertUndoCount = 0;
        int updateUndoCount = 0;
        int deleteUndoCount = 0;
        Set<String> affectedTables = new LinkedHashSet<>();

        int seq = 1;
        for (RawTextBinlogEvent ev : events) {
            String qualified = qualifyTable(ev.db, ev.table, dialect);
            affectedTables.add(ev.db.isEmpty() ? ev.table : (ev.db + "." + ev.table));
            String undoSql;
            List<String> changedCols = new ArrayList<>();

            if ("DELETE".equals(ev.op)) {
                undoSql = buildUndoInsertSql(qualified, ev.beforeCols, dialect);
                insertUndoCount++;
                changedCols.addAll(ev.beforeCols.keySet());
            } else if ("INSERT".equals(ev.op)) {
                undoSql = buildUndoDeleteSql(qualified, ev.afterCols, null, dialect);
                deleteUndoCount++;
                changedCols.addAll(ev.afterCols.keySet());
            } else {
                for (Map.Entry<String, Object> e : ev.beforeCols.entrySet()) {
                    Object afterV = ev.afterCols.get(e.getKey());
                    if (!Objects.equals(e.getValue(), afterV)) {
                        changedCols.add(e.getKey());
                    }
                }
                undoSql = buildUndoUpdateSql(qualified, ev.beforeCols, ev.afterCols, null, dialect);
                updateUndoCount++;
            }

            Map<String, Object> diff = buildDiffItem(seq++, ev.op, ev.db, ev.table, ev.beforeCols, ev.afterCols, changedCols, undoSql);
            diffs.add(diff);
            script.append(undoSql).append("\n");
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalEvents", diffs.size());
        summary.put("insertUndoCount", insertUndoCount);
        summary.put("updateUndoCount", updateUndoCount);
        summary.put("deleteUndoCount", deleteUndoCount);
        summary.put("affectedTables", new ArrayList<>(affectedTables));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dialect", dialect.name().toLowerCase(Locale.ROOT));
        result.put("diffs", diffs);
        result.put("undoScript", script.toString());
        result.put("summary", summary);
        result.put("probeStatus", "PARSED");
        return result;
    }

    /**
     * 纯函数解析 {@code SHOW BINLOG EVENTS} 实时事件流，识别 Table_map、Write/Update/Delete_rows、Query/Xid/Gtid 事务边界并生成 Undo 预览。
     */
    public static Map<String, Object> parseLiveMysqlBinlogEvents(List<EnterprisePowerOpsService.LiveBinlogEventRow> events,
                                                                 String filterDb,
                                                                 String filterTable,
                                                                 List<String> boundColumns,
                                                                 List<String> pkCols,
                                                                 String dialectName) {
        SqlDialect dialect = toSqlDialect(dialectName);
        List<EnterprisePowerOpsService.LiveBinlogEventRow> safeEvents = events != null ? events : Collections.emptyList();
        List<Map<String, Object>> structuredEvents = new ArrayList<>();
        List<Map<String, Object>> diffs = new ArrayList<>();
        StringBuilder undoScript = new StringBuilder();
        undoScript.append("-- Pacer 实时网络 Binlog 闪回分析与逆向补偿脚本\n");

        String currentGtid = "";
        String activeTableDb = filterDb != null ? filterDb : "";
        String activeTableName = filterTable != null ? filterTable : "";
        int rowEventCount = 0;
        int statementDmlCount = 0;
        int insertUndo = 0;
        int updateUndo = 0;
        int deleteUndo = 0;

        Pattern tableMapPattern = Pattern.compile("table_id:\\s*\\d+\\s+\\(([^.\\s)]+)\\.([^\\s)]+)\\)", Pattern.CASE_INSENSITIVE);
        StringBuilder embeddedRowBlocks = new StringBuilder();

        for (EnterprisePowerOpsService.LiveBinlogEventRow ev : safeEvents) {
            if (ev == null) continue;
            String type = ev.eventType() != null ? ev.eventType().trim() : "";
            String info = ev.info() != null ? ev.info().trim() : "";

            if ("Gtid".equalsIgnoreCase(type) || "Anonymous_Gtid".equalsIgnoreCase(type)) {
                currentGtid = info;
            }
            if ("Table_map".equalsIgnoreCase(type)) {
                Matcher tm = tableMapPattern.matcher(info);
                if (tm.find()) {
                    activeTableDb = tm.group(1).replace("`", "").trim();
                    activeTableName = tm.group(2).replace("`", "").trim();
                }
            }

            boolean matchesTarget = true;
            if (filterDb != null && !filterDb.isBlank() && !activeTableDb.isBlank()
                    && !filterDb.equalsIgnoreCase(activeTableDb)) {
                matchesTarget = false;
            }
            if (filterTable != null && !filterTable.isBlank() && !activeTableName.isBlank()
                    && !filterTable.equalsIgnoreCase(activeTableName)) {
                matchesTarget = false;
            }

            boolean isRowEvent = type.startsWith("Write_rows") || type.startsWith("Update_rows") || type.startsWith("Delete_rows");
            boolean isQueryEvent = "Query".equalsIgnoreCase(type);
            if (isRowEvent && matchesTarget) {
                rowEventCount++;
                if (info.contains("### ")) {
                    embeddedRowBlocks.append(info).append('\n');
                }
            }

            if (isQueryEvent && !info.isEmpty()) {
                String cleanInfo = info;
                int semi = info.indexOf(';');
                if (semi > 0 && info.substring(0, semi).trim().toLowerCase(Locale.ROOT).startsWith("use ")) {
                    String useDb = info.substring(4, semi).replace("`", "").trim();
                    if (EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(useDb).matches()) {
                        activeTableDb = useDb;
                    }
                    cleanInfo = info.substring(semi + 1).trim();
                }
                String upper = cleanInfo.toUpperCase(Locale.ROOT);
                if ((upper.startsWith("INSERT ") || upper.startsWith("UPDATE ") || upper.startsWith("DELETE "))
                        && (filterTable == null || filterTable.isBlank()
                        || cleanInfo.toLowerCase(Locale.ROOT).contains(filterTable.toLowerCase(Locale.ROOT)))) {
                    statementDmlCount++;
                    String op = upper.startsWith("INSERT ") ? "INSERT" : (upper.startsWith("UPDATE ") ? "UPDATE" : "DELETE");
                    String noteSql = "-- [pos=" + ev.pos() + ".." + ev.endLogPos() + "] 原语句 (" + op + "): " + cleanInfo;
                    Map<String, Object> diff = buildDiffItem(
                            diffs.size() + 1, op, activeTableDb,
                            activeTableName.isEmpty() ? filterTable : activeTableName,
                            Collections.emptyMap(), Collections.emptyMap(),
                            boundColumns != null ? boundColumns : Collections.emptyList(),
                            noteSql);
                    diff.put("logName", ev.logName());
                    diff.put("pos", ev.pos());
                    diff.put("endLogPos", ev.endLogPos());
                    diff.put("gtid", currentGtid);
                    diffs.add(diff);
                    undoScript.append(noteSql).append('\n');
                }
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("logName", ev.logName());
            item.put("pos", ev.pos());
            item.put("endLogPos", ev.endLogPos());
            item.put("eventType", type);
            item.put("serverId", ev.serverId());
            item.put("gtid", currentGtid);
            item.put("dbName", activeTableDb);
            item.put("tableName", activeTableName);
            item.put("info", info);
            item.put("matchesTarget", matchesTarget);
            structuredEvents.add(item);
        }

        if (!embeddedRowBlocks.isEmpty()) {
            Map<String, Object> rowParsed = parseRowBinlogToUndo(
                    embeddedRowBlocks.toString(),
                    filterDb != null ? filterDb : activeTableDb,
                    filterTable != null ? filterTable : activeTableName,
                    boundColumns,
                    dialect.name());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rowDiffs = (List<Map<String, Object>>) rowParsed.get("diffs");
            @SuppressWarnings("unchecked")
            Map<String, Object> rowSummary = (Map<String, Object>) rowParsed.get("summary");
            if (rowDiffs != null) {
                diffs = rowDiffs;
            }
            undoScript = new StringBuilder(String.valueOf(rowParsed.get("undoScript")));
            if (rowSummary != null) {
                insertUndo = ((Number) rowSummary.getOrDefault("insertUndoCount", 0)).intValue();
                updateUndo = ((Number) rowSummary.getOrDefault("updateUndoCount", 0)).intValue();
                deleteUndo = ((Number) rowSummary.getOrDefault("deleteUndoCount", 0)).intValue();
            }
        } else if (rowEventCount > 0 && diffs.isEmpty()) {
            undoScript.append("-- 检测到 ").append(rowEventCount)
                    .append(" 条 ROW 格式二进制行事件（已绑定字段：")
                    .append(boundColumns != null && !boundColumns.isEmpty() ? String.join(", ", boundColumns) : "待查询表结构")
                    .append("）。\n");
            for (Map<String, Object> evItem : structuredEvents) {
                String t = String.valueOf(evItem.get("eventType"));
                if (Boolean.TRUE.equals(evItem.get("matchesTarget"))
                        && (t.startsWith("Write_rows") || t.startsWith("Update_rows") || t.startsWith("Delete_rows"))) {
                    String op = t.startsWith("Write_rows") ? "INSERT" : (t.startsWith("Update_rows") ? "UPDATE" : "DELETE");
                    Map<String, Object> d = buildDiffItem(
                            diffs.size() + 1, op,
                            String.valueOf(evItem.get("dbName")),
                            String.valueOf(evItem.get("tableName")),
                            Collections.emptyMap(), Collections.emptyMap(),
                            boundColumns != null ? boundColumns : Collections.emptyList(),
                            "-- ROW 事件位点 " + evItem.get("logName") + ":" + evItem.get("pos") + ".." + evItem.get("endLogPos") + " (" + t + ")");
                    d.put("logName", evItem.get("logName"));
                    d.put("pos", evItem.get("pos"));
                    d.put("endLogPos", evItem.get("endLogPos"));
                    d.put("gtid", evItem.get("gtid"));
                    diffs.add(d);
                }
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalBinlogEvents", structuredEvents.size());
        summary.put("matchedRowEvents", rowEventCount);
        summary.put("statementDmlEvents", statementDmlCount);
        summary.put("totalEvents", diffs.size());
        summary.put("insertUndoCount", insertUndo);
        summary.put("updateUndoCount", updateUndo);
        summary.put("deleteUndoCount", deleteUndo);
        summary.put("needsBinaryDump", rowEventCount > 0 && embeddedRowBlocks.isEmpty());

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("events", structuredEvents);
        res.put("diffs", diffs);
        res.put("undoScript", undoScript.toString());
        res.put("summary", summary);
        return res;
    }

    // =========================================================================
    // 5. 公共逆向补偿 Undo SQL 构造工具（严格转义防注入）
    // =========================================================================

    public static String buildUndoInsertSql(String qualifiedTable, Map<String, Object> beforeCols, SqlDialect dialect) {
        List<String> cols = new ArrayList<>();
        List<String> vals = new ArrayList<>();
        for (Map.Entry<String, Object> e : beforeCols.entrySet()) {
            cols.add(quoteIdent(e.getKey(), dialect));
            vals.add(SqlLiteral.of(e.getValue(), dialect));
        }
        return "INSERT INTO " + qualifiedTable + " (" + String.join(", ", cols) + ") VALUES (" + String.join(", ", vals) + ");";
    }

    public static String buildUndoUpdateSql(String qualifiedTable,
                                            Map<String, Object> beforeCols,
                                            Map<String, Object> afterCols,
                                            List<String> pkCols,
                                            SqlDialect dialect) {
        List<String> sets = new ArrayList<>();
        for (Map.Entry<String, Object> e : beforeCols.entrySet()) {
            if (!Objects.equals(e.getValue(), afterCols.get(e.getKey()))) {
                sets.add(quoteIdent(e.getKey(), dialect) + " = " + SqlLiteral.of(e.getValue(), dialect));
            }
        }
        if (sets.isEmpty()) {
            for (Map.Entry<String, Object> e : beforeCols.entrySet()) {
                sets.add(quoteIdent(e.getKey(), dialect) + " = " + SqlLiteral.of(e.getValue(), dialect));
            }
        }
        String where = buildWhereClause(afterCols.isEmpty() ? beforeCols : afterCols, pkCols, dialect);
        String limitSuffix = dialect == SqlDialect.MYSQL ? " LIMIT 1" : "";
        return "UPDATE " + qualifiedTable + " SET " + String.join(", ", sets) + " WHERE " + where + limitSuffix + ";";
    }

    public static String buildUndoDeleteSql(String qualifiedTable,
                                            Map<String, Object> afterCols,
                                            List<String> pkCols,
                                            SqlDialect dialect) {
        String where = buildWhereClause(afterCols, pkCols, dialect);
        String limitSuffix = dialect == SqlDialect.MYSQL ? " LIMIT 1" : "";
        return "DELETE FROM " + qualifiedTable + " WHERE " + where + limitSuffix + ";";
    }

    public static Map<String, Object> buildDiffItem(int idx, String op, String db, String tbl,
                                                    Map<String, Object> before, Map<String, Object> after,
                                                    List<String> changed, String undoSql) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eventIndex", idx);
        m.put("operationType", op);
        m.put("dbName", db != null ? db : "");
        m.put("tableName", tbl);
        m.put("beforeRow", before);
        m.put("afterRow", after);
        m.put("changedColumns", changed);
        m.put("undoSql", undoSql);
        return m;
    }

    public static LinkedHashMap<String, Object> sanitizeRowKeys(Map<String, Object> row) {
        LinkedHashMap<String, Object> clean = new LinkedHashMap<>();
        if (row != null) {
            for (Map.Entry<String, Object> e : row.entrySet()) {
                String safeCol = EnterprisePowerOpsService.validateIdentifier(e.getKey(), "列名");
                clean.put(safeCol, e.getValue());
            }
        }
        return clean;
    }

    private static String buildWhereClause(Map<String, Object> row, List<String> pkCols, SqlDialect dialect) {
        List<String> conds = new ArrayList<>();
        if (pkCols != null && !pkCols.isEmpty()) {
            boolean allPkPresent = true;
            for (String pk : pkCols) {
                if (!row.containsKey(pk)) {
                    allPkPresent = false;
                    break;
                }
            }
            if (allPkPresent) {
                for (String pk : pkCols) {
                    conds.add(buildEqPredicate(pk, row.get(pk), dialect));
                }
                return String.join(" AND ", conds);
            }
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            conds.add(buildEqPredicate(e.getKey(), e.getValue(), dialect));
        }
        return String.join(" AND ", conds);
    }

    private static String buildEqPredicate(String col, Object val, SqlDialect dialect) {
        String qCol = quoteIdent(col, dialect);
        if (val == null) {
            return qCol + " IS NULL";
        }
        return qCol + " = " + SqlLiteral.of(val, dialect);
    }

    // =========================================================================
    // 6. MySQL Wire Protocol v10 底层编解码与加密握手辅助
    // =========================================================================

    private record MysqlWirePacket(int sequenceId, byte[] payload) {
    }

    private record HandshakeGreeting(String serverVersion, long connectionId, int serverCapabilities,
                                     byte[] scramble, String authPluginName) {
    }

    private static HandshakeGreeting parseHandshakeV10(byte[] payload) {
        int pos = 0;
        int protoVer = payload[pos++] & 0xFF;
        if (protoVer != 10) {
            throw new BusinessException("A0502", "不支持的 MySQL 握手协议版本：" + protoVer);
        }
        int nul = indexOfByte(payload, pos, (byte) 0);
        if (nul < 0) {
            throw new BusinessException("A0502", "MySQL 握手包格式损坏（缺少服务端版本结束符）");
        }
        String serverVersion = new String(payload, pos, nul - pos, StandardCharsets.UTF_8);
        pos = nul + 1;

        if (pos + 4 + 8 + 1 + 2 > payload.length) {
            throw new BusinessException("A0502", "MySQL 握手包长度不足");
        }
        long connId = readUInt32LE(payload, pos);
        pos += 4;
        byte[] scramble1 = Arrays.copyOfRange(payload, pos, pos + 8);
        pos += 8;
        pos += 1; // filler 0x00
        int capLow = readUInt16LE(payload, pos);
        pos += 2;

        int capHigh = 0;
        int authDataLen = 0;
        if (pos + 1 + 2 + 2 + 1 + 10 <= payload.length) {
            pos += 1; // charset
            pos += 2; // status flags
            capHigh = readUInt16LE(payload, pos);
            pos += 2;
            authDataLen = payload[pos++] & 0xFF;
            pos += 10; // reserved
        }
        int serverCaps = capLow | (capHigh << 16);

        byte[] scramble = scramble1;
        if ((serverCaps & CLIENT_SECURE_CONNECTION) != 0 && pos < payload.length) {
            int part2Len = Math.max(13, authDataLen - 8);
            int avail = Math.min(part2Len, payload.length - pos);
            int useful = Math.min(12, avail);
            if (useful > 0 && payload[pos + useful - 1] == 0) {
                useful--;
            }
            scramble = new byte[8 + useful];
            System.arraycopy(scramble1, 0, scramble, 0, 8);
            System.arraycopy(payload, pos, scramble, 8, useful);
            pos += avail;
        }

        String authPlugin = "mysql_native_password";
        if ((serverCaps & CLIENT_PLUGIN_AUTH) != 0 && pos < payload.length) {
            int endNul = indexOfByte(payload, pos, (byte) 0);
            int pEnd = endNul >= 0 ? endNul : payload.length;
            if (pEnd > pos) {
                authPlugin = new String(payload, pos, pEnd - pos, StandardCharsets.UTF_8);
            }
        }
        return new HandshakeGreeting(serverVersion, connId, serverCaps, scramble, authPlugin);
    }

    private static byte[] buildHandshakeResponse41(int serverCaps, String username, byte[] authResp, String authPlugin) {
        int clientCaps = CLIENT_LONG_PASSWORD | CLIENT_LONG_FLAG | CLIENT_PROTOCOL_41
                | CLIENT_TRANSACTIONS | CLIENT_SECURE_CONNECTION;
        if ((serverCaps & CLIENT_PLUGIN_AUTH) != 0) {
            clientCaps |= CLIENT_PLUGIN_AUTH;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        writeUInt32LE(out, clientCaps);
        writeUInt32LE(out, MAX_WIRE_PACKET_BYTES);
        out.write(45); // utf8mb4_general_ci
        for (int i = 0; i < 23; i++) {
            out.write(0);
        }
        out.writeBytes(username.getBytes(StandardCharsets.UTF_8));
        out.write(0);
        out.write(authResp.length & 0xFF);
        out.writeBytes(authResp);
        if ((clientCaps & CLIENT_PLUGIN_AUTH) != 0) {
            out.writeBytes(authPlugin.getBytes(StandardCharsets.UTF_8));
            out.write(0);
        }
        return out.toByteArray();
    }

    private static void completeAuthentication(InputStream in, OutputStream out, String password, String initialPlugin) throws IOException {
        for (int step = 0; step < 4; step++) {
            MysqlWirePacket resp = readMysqlPacket(in);
            if (resp == null || resp.payload.length == 0) {
                throw new BusinessException("A0502", "MySQL 认证响应意外关闭");
            }
            int code = resp.payload[0] & 0xFF;
            if (code == 0x00) {
                return; // OK_Packet
            }
            if (code == 0xFF) {
                throw new BusinessException("A0502", "MySQL 二进制日志连接认证失败：" + parseMysqlErrMessage(resp.payload));
            }
            if (code == 0x01) {
                // AuthMoreData (caching_sha2_password)
                int status = resp.payload.length > 1 ? (resp.payload[1] & 0xFF) : 0;
                if (status == 0x03) {
                    // FAST_AUTH_SUCCESS -> 继续读取紧随其后的 OK 包
                    continue;
                }
                throw new BusinessException("A0502", "目标实例要求 caching_sha2_password 完整公钥交换认证（建议启用 TLS 或使用 mysql_native_password 账号）");
            }
            if (code == 0xFE) {
                // AuthSwitchRequest
                int nul = indexOfByte(resp.payload, 1, (byte) 0);
                String newPlugin = nul > 1
                        ? new String(resp.payload, 1, nul - 1, StandardCharsets.UTF_8)
                        : initialPlugin;
                int dataStart = nul >= 0 ? nul + 1 : resp.payload.length;
                int dataLen = Math.max(0, resp.payload.length - dataStart);
                if (dataLen > 0 && resp.payload[dataStart + dataLen - 1] == 0) {
                    dataLen--;
                }
                byte[] newScramble = Arrays.copyOfRange(resp.payload, dataStart, dataStart + dataLen);
                byte[] switchResp = computeAuthResponse(newPlugin, password, newScramble);
                writeMysqlPacket(out, (resp.sequenceId + 1) & 0xFF, switchResp);
                continue;
            }
            throw new BusinessException("A0502", "无法识别的 MySQL 认证响应码：0x" + Integer.toHexString(code));
        }
        throw new BusinessException("A0502", "MySQL 认证协商超过最大轮次");
    }

    private static void tryNegotiateBinlogChecksum(InputStream in, OutputStream out) {
        try {
            byte[] sql = "SET @master_binlog_checksum = @@global.binlog_checksum".getBytes(StandardCharsets.UTF_8);
            byte[] payload = new byte[1 + sql.length];
            payload[0] = COM_QUERY;
            System.arraycopy(sql, 0, payload, 1, sql.length);
            writeMysqlPacket(out, 0, payload);
            readMysqlPacket(in);
        } catch (Exception ignored) {
        }
    }

    private static byte[] buildComBinlogDumpPacket(long binlogPos, int flags, int serverId, String binlogFile) {
        byte[] fileBytes = binlogFile.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(11 + fileBytes.length);
        out.write(COM_BINLOG_DUMP);
        writeUInt32LE(out, binlogPos);
        writeUInt16LE(out, flags);
        writeUInt32LE(out, serverId);
        out.writeBytes(fileBytes);
        return out.toByteArray();
    }

    static byte[] computeAuthResponse(String pluginName, String password, byte[] scramble) {
        if (password == null || password.isEmpty()) {
            return new byte[0];
        }
        byte[] pwdBytes = password.getBytes(StandardCharsets.UTF_8);
        byte[] seed = scramble != null ? scramble : new byte[0];
        if ("caching_sha2_password".equalsIgnoreCase(pluginName)) {
            // SHA256(pwd) XOR SHA256(SHA256(SHA256(pwd)) || scramble)
            byte[] stage1 = digest("SHA-256", pwdBytes);
            byte[] stage2 = digest("SHA-256", stage1);
            byte[] combined = new byte[stage2.length + seed.length];
            System.arraycopy(stage2, 0, combined, 0, stage2.length);
            System.arraycopy(seed, 0, combined, stage2.length, seed.length);
            byte[] stage3 = digest("SHA-256", combined);
            return xorBytes(stage1, stage3);
        }
        // mysql_native_password: SHA1(pwd) XOR SHA1(scramble || SHA1(SHA1(pwd)))
        byte[] stage1 = digest("SHA-1", pwdBytes);
        byte[] stage2 = digest("SHA-1", stage1);
        byte[] combined = new byte[seed.length + stage2.length];
        System.arraycopy(seed, 0, combined, 0, seed.length);
        System.arraycopy(stage2, 0, combined, seed.length, stage2.length);
        byte[] stage3 = digest("SHA-1", combined);
        return xorBytes(stage1, stage3);
    }

    private static MysqlWirePacket readMysqlPacket(InputStream in) throws IOException {
        byte[] header = readFully(in, 4);
        int payloadLen = (header[0] & 0xFF) | ((header[1] & 0xFF) << 8) | ((header[2] & 0xFF) << 16);
        int seqId = header[3] & 0xFF;
        if (payloadLen > MAX_WIRE_PACKET_BYTES) {
            throw new IOException("MySQL 数据包超过安全上限：" + payloadLen);
        }
        byte[] firstPayload = readFully(in, payloadLen);
        if (payloadLen < 0xFFFFFF) {
            return new MysqlWirePacket(seqId, firstPayload);
        }
        ByteArrayOutputStream combined = new ByteArrayOutputStream(payloadLen * 2);
        combined.writeBytes(firstPayload);
        int lastSeq = seqId;
        while (payloadLen == 0xFFFFFF) {
            byte[] nextHdr = readFully(in, 4);
            payloadLen = (nextHdr[0] & 0xFF) | ((nextHdr[1] & 0xFF) << 8) | ((nextHdr[2] & 0xFF) << 16);
            lastSeq = nextHdr[3] & 0xFF;
            if (combined.size() + payloadLen > MAX_WIRE_PACKET_BYTES * 2) {
                throw new IOException("MySQL 分片数据包超过安全上限");
            }
            combined.writeBytes(readFully(in, payloadLen));
        }
        return new MysqlWirePacket(lastSeq, combined.toByteArray());
    }

    private static void writeMysqlPacket(OutputStream out, int sequenceId, byte[] payload) throws IOException {
        int len = payload.length;
        out.write(len & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write(sequenceId & 0xFF);
        out.write(payload);
        out.flush();
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(data, offset, length - offset);
            if (n < 0) {
                throw new EOFException("MySQL 网络流提前结束");
            }
            offset += n;
        }
        return data;
    }

    private static String parseMysqlErrMessage(byte[] payload) {
        if (payload == null || payload.length < 3) {
            return "未知协议错误";
        }
        int errCode = readUInt16LE(payload, 1);
        int msgStart = 3;
        if (payload.length >= 9 && payload[3] == '#') {
            msgStart = 9; // 跳过 '#' + 5B SQLSTATE
        }
        String msg = msgStart < payload.length
                ? new String(payload, msgStart, payload.length - msgStart, StandardCharsets.UTF_8)
                : "";
        return "ERR-" + errCode + (msg.isEmpty() ? "" : (" " + msg));
    }

    // =========================================================================
    // 7. 文本 ROW Binlog 辅助与低阶字节操作工具
    // =========================================================================

    private static final class RawTextBinlogEvent {
        final String op;
        final String db;
        final String table;
        final LinkedHashMap<String, Object> beforeCols = new LinkedHashMap<>();
        final LinkedHashMap<String, Object> afterCols = new LinkedHashMap<>();

        RawTextBinlogEvent(String op, String db, String table) {
            this.op = op;
            this.db = db;
            this.table = table;
        }
    }

    private record ParsedBinlogValue(String colName, Object value) {
    }

    private static ParsedBinlogValue parseBinlogColumnValue(String rawExpr, int oneBasedIdx, List<String> overrideCols) {
        String expr = rawExpr;
        String hintCol = null;
        int commentIdx = findOutsideQuotesComment(expr);
        if (commentIdx >= 0) {
            String comment = expr.substring(commentIdx);
            Matcher hintM = Pattern.compile("col=([A-Za-z0-9_$]{1,64})").matcher(comment);
            if (hintM.find()) {
                hintCol = hintM.group(1);
            }
            expr = expr.substring(0, commentIdx).trim();
        }
        String colName;
        if (overrideCols != null && oneBasedIdx >= 1 && oneBasedIdx <= overrideCols.size()) {
            colName = overrideCols.get(oneBasedIdx - 1);
        } else if (hintCol != null && EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(hintCol).matches()) {
            colName = hintCol;
        } else {
            colName = "col_" + oneBasedIdx;
        }

        Object value;
        if ("NULL".equalsIgnoreCase(expr)) {
            value = null;
        } else if (expr.length() >= 2 && expr.startsWith("'") && expr.endsWith("'")) {
            value = unescapeBinlogString(expr.substring(1, expr.length() - 1));
        } else if (expr.matches("^-?\\d+$")) {
            try {
                value = Long.parseLong(expr);
            } catch (NumberFormatException e) {
                value = new BigDecimal(expr);
            }
        } else if (expr.matches("^-?\\d+\\.\\d+$")) {
            value = new BigDecimal(expr);
        } else {
            value = expr;
        }
        return new ParsedBinlogValue(colName, value);
    }

    private static int findOutsideQuotesComment(String s) {
        boolean inQuote = false;
        for (int i = 0; i < s.length() - 1; i++) {
            char c = s.charAt(i);
            if (c == '\\' && inQuote) {
                i++;
                continue;
            }
            if (c == '\'') {
                if (inQuote && i + 1 < s.length() && s.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                inQuote = !inQuote;
            } else if (!inQuote && c == '/' && s.charAt(i + 1) == '*') {
                return i;
            }
        }
        return -1;
    }

    private static String unescapeBinlogString(String inner) {
        StringBuilder sb = new StringBuilder(inner.length());
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '\\' && i + 1 < inner.length()) {
                char next = inner.charAt(++i);
                switch (next) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '\\' -> sb.append('\\');
                    case '\'' -> sb.append('\'');
                    case '"' -> sb.append('"');
                    default -> sb.append(next);
                }
            } else if (c == '\'' && i + 1 < inner.length() && inner.charAt(i + 1) == '\'') {
                sb.append('\'');
                i++;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String resolveColumnName(int zeroBasedIdx, TableMapMeta meta, List<String> overrideCols) {
        if (overrideCols != null && zeroBasedIdx < overrideCols.size()) {
            return overrideCols.get(zeroBasedIdx);
        }
        if (meta.optionalColumnNames() != null && zeroBasedIdx < meta.optionalColumnNames().size()) {
            String candidate = meta.optionalColumnNames().get(zeroBasedIdx);
            if (candidate != null && EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(candidate).matches()) {
                return candidate;
            }
        }
        return "col_" + (zeroBasedIdx + 1);
    }

    private static LinkedHashMap<String, Object> remapColumnNamesIfNeeded(Map<String, Object> row, List<String> overrideCols) {
        LinkedHashMap<String, Object> mapped = new LinkedHashMap<>();
        if (row == null || row.isEmpty()) {
            return mapped;
        }
        int idx = 0;
        for (Map.Entry<String, Object> e : row.entrySet()) {
            String key = e.getKey();
            if (overrideCols != null && idx < overrideCols.size() && key.startsWith("col_")) {
                key = overrideCols.get(idx);
            }
            mapped.put(key, e.getValue());
            idx++;
        }
        return mapped;
    }

    private static List<String> sanitizeColumnNames(List<String> cols) {
        List<String> out = new ArrayList<>();
        if (cols != null) {
            for (String c : cols) {
                if (c != null && !c.isBlank()) {
                    out.add(EnterprisePowerOpsService.validateIdentifier(c, "列名"));
                }
            }
        }
        return out;
    }

    private static boolean matchesFilter(String schema, String table, String filterDb, String filterTable) {
        if (filterDb != null && !filterDb.isBlank() && schema != null && !schema.isBlank()
                && !filterDb.equalsIgnoreCase(schema)) {
            return false;
        }
        if (filterTable != null && !filterTable.isBlank() && table != null && !table.isBlank()
                && !filterTable.equalsIgnoreCase(table)) {
            return false;
        }
        return true;
    }

    private static int getPostHeaderLength(StreamDecodeContext ctx, int eventType, int defaultLen) {
        int idx = eventType - 1;
        if (ctx.postHeaderLengths != null && idx >= 0 && idx < ctx.postHeaderLengths.length) {
            int v = ctx.postHeaderLengths[idx] & 0xFF;
            if (v > 0) return v;
        }
        return defaultLen;
    }

    public static String eventTypeName(int eventType) {
        return switch (eventType) {
            case EVENT_QUERY -> "Query";
            case EVENT_ROTATE -> "Rotate";
            case EVENT_FORMAT_DESCRIPTION -> "Format_desc";
            case EVENT_XID -> "Xid";
            case EVENT_TABLE_MAP -> "Table_map";
            case EVENT_WRITE_ROWS_V1 -> "Write_rows_v1";
            case EVENT_UPDATE_ROWS_V1 -> "Update_rows_v1";
            case EVENT_DELETE_ROWS_V1 -> "Delete_rows_v1";
            case EVENT_WRITE_ROWS_V2 -> "Write_rows";
            case EVENT_UPDATE_ROWS_V2 -> "Update_rows";
            case EVENT_DELETE_ROWS_V2 -> "Delete_rows";
            case EVENT_GTID_LOG -> "Gtid";
            case EVENT_ANONYMOUS_GTID -> "Anonymous_Gtid";
            default -> "Event_0x" + Integer.toHexString(eventType);
        };
    }

    private static SqlDialect toSqlDialect(String dbType) {
        if (dbType == null) return SqlDialect.MYSQL;
        return switch (dbType.trim().toLowerCase(Locale.ROOT)) {
            case "postgresql", "postgres", "opengauss", "kingbase" -> SqlDialect.POSTGRES;
            case "oracle", "dameng", "dm" -> SqlDialect.ORACLE;
            default -> SqlDialect.MYSQL;
        };
    }

    private static String quoteIdent(String ident, SqlDialect dialect) {
        EnterprisePowerOpsService.validateIdentifier(ident, "对象标识符");
        return dialect == SqlDialect.MYSQL ? ("`" + ident + "`") : ("\"" + ident + "\"");
    }

    private static String qualifyTable(String dbName, String tableName, SqlDialect dialect) {
        String safeTable = EnterprisePowerOpsService.validateIdentifier(tableName, "表名");
        if (dbName != null && !dbName.trim().isEmpty()) {
            String safeDb = EnterprisePowerOpsService.validateIdentifier(dbName, "库名");
            return quoteIdent(safeDb, dialect) + "." + quoteIdent(safeTable, dialect);
        }
        return quoteIdent(safeTable, dialect);
    }

    private record PackedInt(long value, int nextOffset) {
    }

    private static PackedInt readPackedInt(byte[] buf, int pos, int end) {
        if (pos >= end) return new PackedInt(0, pos);
        int first = buf[pos] & 0xFF;
        if (first < 251) {
            return new PackedInt(first, pos + 1);
        }
        if (first == 252 && pos + 3 <= end) {
            return new PackedInt(readUInt16LE(buf, pos + 1), pos + 3);
        }
        if (first == 253 && pos + 4 <= end) {
            return new PackedInt(readUIntLE(buf, pos + 1, 3), pos + 4);
        }
        if (first == 254 && pos + 9 <= end) {
            return new PackedInt(readInt64LE(buf, pos + 1), pos + 9);
        }
        return new PackedInt(0, pos + 1);
    }

    private static int readUInt16LE(byte[] buf, int pos) {
        return (buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8);
    }

    private static long readUInt32LE(byte[] buf, int pos) {
        return ((long) (buf[pos] & 0xFF))
                | (((long) (buf[pos + 1] & 0xFF)) << 8)
                | (((long) (buf[pos + 2] & 0xFF)) << 16)
                | (((long) (buf[pos + 3] & 0xFF)) << 24);
    }

    private static long readInt64LE(byte[] buf, int pos) {
        return ByteBuffer.wrap(buf, pos, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
    }

    private static long readUIntLE(byte[] buf, int pos, int byteCount) {
        long val = 0L;
        for (int i = 0; i < byteCount; i++) {
            val |= ((long) (buf[pos + i] & 0xFF)) << (8 * i);
        }
        return val;
    }

    private static long readUIntBE(byte[] buf, int pos, int byteCount) {
        long val = 0L;
        for (int i = 0; i < byteCount; i++) {
            val = (val << 8) | (buf[pos + i] & 0xFFL);
        }
        return val;
    }

    private static void writeUInt16LE(OutputStream out, int val) {
        try {
            out.write(val & 0xFF);
            out.write((val >>> 8) & 0xFF);
        } catch (IOException ignored) {
        }
    }

    private static void writeUInt32LE(OutputStream out, long val) {
        try {
            out.write((int) (val & 0xFF));
            out.write((int) ((val >>> 8) & 0xFF));
            out.write((int) ((val >>> 16) & 0xFF));
            out.write((int) ((val >>> 24) & 0xFF));
        } catch (IOException ignored) {
        }
    }

    private static String readFixedNullTrimmedString(byte[] buf, int pos, int len) {
        int end = pos + Math.min(len, buf.length - pos);
        int nul = pos;
        while (nul < end && buf[nul] != 0) {
            nul++;
        }
        return new String(buf, pos, nul - pos, StandardCharsets.UTF_8).trim();
    }

    private static int indexOfByte(byte[] buf, int from, byte target) {
        for (int i = from; i < buf.length; i++) {
            if (buf[i] == target) return i;
        }
        return -1;
    }

    private static boolean isBitSet(byte[] bitmap, int bitIndex) {
        int byteIdx = bitIndex >>> 3;
        if (byteIdx < 0 || byteIdx >= bitmap.length) return false;
        return (bitmap[byteIdx] & (1 << (bitIndex & 7))) != 0;
    }

    private static int countSetBits(byte[] bitmap, int bitCount) {
        int count = 0;
        for (int i = 0; i < bitCount; i++) {
            if (isBitSet(bitmap, i)) count++;
        }
        return count;
    }

    private static byte[] digest(String algo, byte[] input) {
        try {
            MessageDigest md = MessageDigest.getInstance(algo);
            return md.digest(input);
        } catch (Exception ex) {
            throw new IllegalStateException("摘要算法不可用：" + algo, ex);
        }
    }

    private static byte[] xorBytes(byte[] a, byte[] b) {
        int len = Math.min(a.length, b.length);
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) (a[i] ^ b[i]);
        }
        return out;
    }
}
