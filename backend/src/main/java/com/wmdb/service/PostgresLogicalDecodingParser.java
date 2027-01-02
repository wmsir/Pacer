package com.wmdb.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SysUser;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.rollback.SqlLiteral;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 纯 Java PostgreSQL 逻辑复制协议解码器（{@code pgoutput} 二进制帧 + {@code wal2json} v1/v2）
 * 与跨引擎（MySQL Binlog / PostgreSQL 逻辑日志）统一逆向闪回补偿 Undo SQL 生成器（V17）
 * <p>
 * 支持的 {@code pgoutput} 二进制消息类型：
 * <ul>
 *   <li>{@code 'B'} Begin：事务最终 LSN、提交时间戳（PG Epoch 2000-01-01 UTC 微秒）、事务 Xid；</li>
 *   <li>{@code 'R'} Relation：关系 OID、Schema、表名、Replica Identity 级别及全部列定义（Key 标志、列名、PG 类型 OID、Typmod）；</li>
 *   <li>{@code 'I'} Insert：{@code 'N'} 新行 TupleData（支持 NULL {@code 'n'}、未变更 TOAST {@code 'u'}、文本值 {@code 't'}、二进制值 {@code 'b'}）；</li>
 *   <li>{@code 'U'} Update：可选 {@code 'K'/'O'} 旧行/主键 TupleData + {@code 'N'} 新行 TupleData（自动继承未变更 TOAST 列值）；</li>
 *   <li>{@code 'D'} Delete：{@code 'K'/'O'} 主键或完整旧行 TupleData；</li>
 *   <li>{@code 'C'} Commit：Flags、Commit LSN、End LSN、提交时间戳；</li>
 *   <li>兼容外层 {@code 'w'} XLogData 复制流帧自动解包与 4 字节大端长度前缀多帧字节流解码。</li>
 * </ul>
 * </p>
 */
@Slf4j
@Service
public class PostgresLogicalDecodingParser {

    public static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");
    /** PostgreSQL 时间纪元 2000-01-01T00:00:00Z 与 Unix Epoch 1970-01-01T00:00:00Z 的微秒差值 */
    public static final long PG_EPOCH_OFFSET_MICROS = 946_684_800_000_000L;

    // 常用 PostgreSQL 内置类型 OID
    public static final int OID_BOOL = 16;
    public static final int OID_BYTEA = 17;
    public static final int OID_INT8 = 20;
    public static final int OID_INT2 = 21;
    public static final int OID_INT4 = 23;
    public static final int OID_TEXT = 25;
    public static final int OID_JSON = 114;
    public static final int OID_FLOAT4 = 700;
    public static final int OID_FLOAT8 = 701;
    public static final int OID_VARCHAR = 1043;
    public static final int OID_DATE = 1082;
    public static final int OID_TIMESTAMP = 1114;
    public static final int OID_TIMESTAMPTZ = 1184;
    public static final int OID_NUMERIC = 1700;
    public static final int OID_UUID = 2950;
    public static final int OID_JSONB = 3802;

    private static final ObjectMapper SHARED_MAPPER = new ObjectMapper();

    private final DbInstanceService dbInstanceService;
    private final TicketService ticketService;

    @Autowired
    public PostgresLogicalDecodingParser(
            @Autowired(required = false) DbInstanceService dbInstanceService,
            @Autowired(required = false) TicketService ticketService) {
        this.dbInstanceService = dbInstanceService;
        this.ticketService = ticketService;
    }

    public PostgresLogicalDecodingParser() {
        this(null, null);
    }

    // =========================================================================
    // 核心不可变模型定义
    // =========================================================================

    public record PgColumnMeta(String name, int typeOid, int typeModifier, boolean replicaIdentityKey) {
    }

    public record PgRelationMeta(
            int relationId,
            String schemaName,
            String tableName,
            char replicaIdentity,
            List<PgColumnMeta> columns) {

        public List<String> keyColumnNames() {
            List<String> keys = new ArrayList<>();
            for (PgColumnMeta col : columns) {
                if (col.replicaIdentityKey()) {
                    keys.add(col.name());
                }
            }
            return keys;
        }
    }

    public record PgProtocolFrame(
            char messageType,
            long lsn,
            Long xid,
            Instant commitTimestamp,
            Integer relationId,
            String schemaName,
            String tableName,
            String operationType,
            boolean keyOnlyOldTuple,
            LinkedHashMap<String, Object> beforeRow,
            LinkedHashMap<String, Object> afterRow,
            List<String> keyColumns) {
    }

    public record UnifiedRowChange(
            String sourceFormat,
            String operationType,
            String schemaName,
            String tableName,
            List<String> primaryKeyColumns,
            LinkedHashMap<String, Object> beforeRow,
            LinkedHashMap<String, Object> afterRow,
            boolean partialDeleteKeyOnly,
            String positionOrLsn,
            Long transactionId) {
    }

    public record PgDecodeSummary(
            String format,
            List<PgProtocolFrame> frames,
            List<UnifiedRowChange> rowChanges,
            Map<Integer, PgRelationMeta> relations,
            Long lastXid,
            long lastLsn) {
    }

    public record FlashbackUndoResult(
            String dialect,
            String undoScript,
            List<String> statements,
            List<Map<String, Object>> diffs,
            int insertUndoCount,
            int updateUndoCount,
            int deleteUndoCount,
            List<String> warnings) {
    }

    public static final class PgOutputDecodeContext {
        private final Map<Integer, PgRelationMeta> relations = new LinkedHashMap<>();
        private Long currentXid;
        private long lastLsn;
        private Instant currentTxCommitTime;

        public Map<Integer, PgRelationMeta> relations() {
            return relations;
        }
    }

    // =========================================================================
    // 1. Controller 服务入口（/flashback/decode-pg-logical & /flashback/generate-undo）
    // =========================================================================

    public Map<String, Object> decodeLogicalPayload(SysUser user, Map<String, Object> req) {
        requireUser(user);
        if (req == null) {
            throw new BusinessException("A0400", "逻辑复制日志解码请求参数不能为空");
        }
        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId != null && dbInstanceService != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
        }

        String format = str(req.get("format")).toUpperCase(Locale.ROOT);
        String payloadBase64 = str(req.get("payloadBase64"));
        if (payloadBase64.isEmpty()) payloadBase64 = str(req.get("pgoutputBase64"));
        String wal2jsonText = req.get("wal2jsonText") != null ? String.valueOf(req.get("wal2jsonText")).trim()
                : (req.get("payload") != null ? String.valueOf(req.get("payload")).trim() : "");
        String filterSchema = validateOptionalIdent(str(req.get("schemaName")));
        String filterTable = validateOptionalIdent(str(req.get("tableName")));
        List<String> pkCols = parseIdentList(req.get("primaryKeyColumns"), "主键列");
        boolean generateUndo = !Boolean.FALSE.equals(parseBool(req.get("generateUndo")));

        PgDecodeSummary decoded;
        if ("PGOUTPUT".equals(format) || "PGOUTPUT_BASE64".equals(format) || !payloadBase64.isEmpty()) {
            if (payloadBase64.isEmpty()) {
                throw new BusinessException("A0400", "pgoutput 二进制解码模式必须提供 Base64 编码载荷 payloadBase64");
            }
            decoded = decodePgOutputBase64(payloadBase64);
        } else if (!wal2jsonText.isEmpty()) {
            decoded = decodeWal2Json(wal2jsonText);
        } else {
            throw new BusinessException("A0400", "请提供 pgoutput Base64 二进制载荷（payloadBase64）或 wal2json 事件文本（wal2jsonText）");
        }

        List<UnifiedRowChange> filtered = filterChanges(decoded.rowChanges(), filterSchema, filterTable);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("format", decoded.format());
        out.put("frameCount", decoded.frames().size());
        out.put("relationCount", decoded.relations().size());
        out.put("rowChangeCount", filtered.size());
        out.put("lastXid", decoded.lastXid());
        out.put("lastLsnHex", formatLsn(decoded.lastLsn()));
        out.put("changes", filtered);

        if (generateUndo) {
            FlashbackUndoResult undo = generateFlashbackUndoSql(filtered, "postgresql", pkCols);
            out.put("undoScript", undo.undoScript());
            out.put("undoStatements", undo.statements());
            out.put("diffs", undo.diffs());
            out.put("warnings", undo.warnings());
            out.put("summary", Map.of(
                    "totalEvents", undo.diffs().size(),
                    "insertUndoCount", undo.insertUndoCount(),
                    "updateUndoCount", undo.updateUndoCount(),
                    "deleteUndoCount", undo.deleteUndoCount()));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> generateUnifiedFlashbackUndo(SysUser user, Map<String, Object> req) {
        requireUser(user);
        if (req == null) {
            throw new BusinessException("A0400", "统一逆向闪回补偿生成参数不能为空");
        }
        Long instanceId = parseLong(req.get("instanceId"));
        DbInstance instance = null;
        if (instanceId != null && dbInstanceService != null) {
            instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        }
        String dialect = str(req.get("dialect"));
        if (dialect.isEmpty()) {
            dialect = instance != null ? JdbcUrlSecurityValidator.validateDbType(instance.getDbType()) : "postgresql";
        }
        String defaultSchema = validateOptionalIdent(!str(req.get("schemaName")).isEmpty()
                ? str(req.get("schemaName")) : str(req.get("dbName")));
        String defaultTable = validateOptionalIdent(str(req.get("tableName")));
        List<String> pkCols = parseIdentList(req.get("primaryKeyColumns"), "主键列");

        List<UnifiedRowChange> changes = new ArrayList<>();
        if (!str(req.get("pgoutputBase64")).isEmpty()) {
            changes.addAll(decodePgOutputBase64(str(req.get("pgoutputBase64"))).rowChanges());
        } else if (!str(req.get("wal2jsonText")).isEmpty()) {
            changes.addAll(decodeWal2Json(String.valueOf(req.get("wal2jsonText"))).rowChanges());
        } else if (!str(req.get("mysqlBinlogBase64")).isEmpty()) {
            List<String> colNames = parseIdentList(req.get("columnNames"), "列名");
            MysqlBinaryLogPacketDecoder.BinlogDecodeResult bin = MysqlBinaryLogPacketDecoder.decodeBinlogBase64(
                    str(req.get("mysqlBinlogBase64")), defaultSchema, defaultTable, colNames);
            changes.addAll(fromMysqlDecodedRows(bin.rowChanges(), defaultSchema, defaultTable, pkCols));
            if (str(req.get("dialect")).isEmpty()) dialect = "mysql";
        } else if (req.get("changes") instanceof List<?> rawChanges) {
            for (Object item : rawChanges) {
                if (item instanceof Map<?, ?> m) {
                    changes.add(parseChangeMap((Map<String, Object>) m, defaultSchema, defaultTable, pkCols));
                }
            }
        } else {
            throw new BusinessException("A0400", "请提供待生成闪回补偿的变更行集合（changes / pgoutputBase64 / wal2jsonText / mysqlBinlogBase64）");
        }

        List<UnifiedRowChange> filtered = filterChanges(changes, defaultSchema, defaultTable);
        FlashbackUndoResult undo = generateFlashbackUndoSql(filtered, dialect, pkCols);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dialect", undo.dialect());
        out.put("undoScript", undo.undoScript());
        out.put("statements", undo.statements());
        out.put("diffs", undo.diffs());
        out.put("warnings", undo.warnings());
        out.put("summary", Map.of(
                "totalEvents", undo.diffs().size(),
                "insertUndoCount", undo.insertUndoCount(),
                "updateUndoCount", undo.updateUndoCount(),
                "deleteUndoCount", undo.deleteUndoCount()));

        if (Boolean.TRUE.equals(parseBool(req.get("createTicket")))
                && instance != null && ticketService != null && !undo.statements().isEmpty()) {
            String reason = !str(req.get("reason")).isEmpty()
                    ? str(req.get("reason"))
                    : "统一逻辑日志逆向闪回补偿恢复（共 " + undo.statements().size() + " 条补偿语句）";
            try {
                SqlTicket ticket = ticketService.submitTicket(
                        user.getUsername(), instance.getId(), defaultSchema, "DML_CHANGE",
                        reason, undo.undoScript(), null, undo.statements().size(), null, null);
                out.put("ticketCreated", ticket != null);
                out.put("ticketId", ticket != null && ticket.getId() != null ? String.valueOf(ticket.getId()) : null);
            } catch (BusinessException be) {
                throw be;
            } catch (Exception ex) {
                throw new BusinessException("B0500", "创建闪回恢复审批工单失败：" + ex.getMessage());
            }
        }
        return out;
    }

    // =========================================================================
    // 2. 纯 Java PostgreSQL pgoutput 二进制帧解码器
    // =========================================================================

    public static PgDecodeSummary decodePgOutputBase64(String base64Payload) {
        if (base64Payload == null || base64Payload.isBlank()) {
            throw new BusinessException("A0400", "pgoutput Base64 数据块不能为空");
        }
        byte[] raw;
        try {
            raw = Base64.getMimeDecoder().decode(base64Payload.trim());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException("A0400", "pgoutput Base64 编码格式非法：" + ex.getMessage());
        }
        return decodePgOutputStream(raw);
    }

    /**
     * 解码单条原始 {@code pgoutput} 消息或 4 字节大端长度前缀打包的多条 {@code pgoutput} 消息流。
     */
    public static PgDecodeSummary decodePgOutputStream(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new BusinessException("A0400", "pgoutput 二进制字节流不能为空");
        }
        // 判断是否为单帧直接报文（首字节为合法 pgoutput 消息标识且不满足 4B 长度帧切分）
        if (isKnownPgOutputTag(payload[0]) && !looksLikeLengthPrefixedStream(payload)) {
            return decodePgOutputMessages(List.of(payload));
        }
        List<byte[]> frames = new ArrayList<>();
        ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
        while (buf.remaining() >= 4) {
            int frameLen = buf.getInt();
            if (frameLen <= 0 || frameLen > buf.remaining() || frameLen > 32 * 1024 * 1024) {
                throw new BusinessException("A0400", "pgoutput 帧长度头损坏或越界：" + frameLen);
            }
            byte[] msg = new byte[frameLen];
            buf.get(msg);
            frames.add(msg);
        }
        if (buf.hasRemaining()) {
            throw new BusinessException("A0400", "pgoutput 二进制流尾部存在不完整残帧（剩余 " + buf.remaining() + " 字节）");
        }
        return decodePgOutputMessages(frames);
    }

    public static PgDecodeSummary decodePgOutputMessages(List<byte[]> messages) {
        PgOutputDecodeContext ctx = new PgOutputDecodeContext();
        List<PgProtocolFrame> frames = new ArrayList<>();
        List<UnifiedRowChange> changes = new ArrayList<>();

        if (messages != null) {
            for (byte[] rawMsg : messages) {
                if (rawMsg == null || rawMsg.length == 0) continue;
                PgProtocolFrame frame = decodeSinglePgOutputFrame(rawMsg, ctx);
                if (frame == null) continue;
                frames.add(frame);
                if (frame.operationType() != null) {
                    changes.add(new UnifiedRowChange(
                            "PGOUTPUT",
                            frame.operationType(),
                            frame.schemaName(),
                            frame.tableName(),
                            frame.keyColumns(),
                            frame.beforeRow(),
                            frame.afterRow(),
                            frame.keyOnlyOldTuple(),
                            formatLsn(frame.lsn()),
                            frame.xid()));
                }
            }
        }
        return new PgDecodeSummary("PGOUTPUT", frames, changes,
                new LinkedHashMap<>(ctx.relations), ctx.currentXid, ctx.lastLsn);
    }

    public static PgProtocolFrame decodeSinglePgOutputFrame(byte[] raw, PgOutputDecodeContext ctx) {
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
        char tag = (char) (buf.get() & 0xFF);

        // 自动剥离外层 PostgreSQL Streaming Replication XLogData ('w') 包装头（24B：startLsn + endLsn + sendTime）
        if (tag == 'w') {
            if (buf.remaining() < 25) {
                throw new BusinessException("A0400", "XLogData ('w') 复制包装帧长度不足");
            }
            long walStart = buf.getLong();
            long walEnd = buf.getLong();
            buf.getLong(); // serverClockMicros
            ctx.lastLsn = Math.max(walStart, walEnd);
            tag = (char) (buf.get() & 0xFF);
        }

        return switch (tag) {
            case 'B' -> {
                requireRemaining(buf, 20, "Begin('B')");
                long finalLsn = buf.getLong();
                long commitMicros = buf.getLong();
                long xidUnsigned = Integer.toUnsignedLong(buf.getInt());
                ctx.lastLsn = finalLsn;
                ctx.currentXid = xidUnsigned;
                ctx.currentTxCommitTime = pgMicrosToInstant(commitMicros);
                yield new PgProtocolFrame('B', finalLsn, xidUnsigned, ctx.currentTxCommitTime,
                        null, null, null, null, false, null, null, Collections.emptyList());
            }
            case 'R' -> {
                requireRemaining(buf, 7, "Relation('R')");
                int relId = buf.getInt();
                String schema = readCString(buf);
                if (schema.isEmpty()) schema = "public";
                String table = readCString(buf);
                validateIdent(schema, "PG Schema");
                validateIdent(table, "PG 表名");
                char replicaIdent = (char) (buf.get() & 0xFF);
                int colCount = Short.toUnsignedInt(buf.getShort());
                if (colCount > 2048) {
                    throw new BusinessException("A0400", "pgoutput Relation 列数超出安全上限：" + colCount);
                }
                List<PgColumnMeta> cols = new ArrayList<>(colCount);
                for (int i = 0; i < colCount; i++) {
                    requireRemaining(buf, 10, "Relation Column");
                    boolean isKey = (buf.get() & 0x01) != 0;
                    String colName = readCString(buf);
                    validateIdent(colName, "PG 列名");
                    int typeOid = buf.getInt();
                    int typMod = buf.getInt();
                    cols.add(new PgColumnMeta(colName, typeOid, typMod, isKey));
                }
                PgRelationMeta meta = new PgRelationMeta(relId, schema, table, replicaIdent, cols);
                ctx.relations.put(relId, meta);
                yield new PgProtocolFrame('R', ctx.lastLsn, ctx.currentXid, ctx.currentTxCommitTime,
                        relId, schema, table, null, false, null, null, meta.keyColumnNames());
            }
            case 'I' -> {
                requireRemaining(buf, 7, "Insert('I')");
                int relId = buf.getInt();
                PgRelationMeta rel = requireRelation(ctx, relId);
                char tupleTag = (char) (buf.get() & 0xFF);
                if (tupleTag != 'N') {
                    throw new BusinessException("A0400", "pgoutput Insert 消息缺少 'N' TupleData 标记（实际：" + tupleTag + "）");
                }
                LinkedHashMap<String, Object> newRow = readTupleData(buf, rel, null, false);
                yield new PgProtocolFrame('I', ctx.lastLsn, ctx.currentXid, ctx.currentTxCommitTime,
                        relId, rel.schemaName(), rel.tableName(), "INSERT", false,
                        new LinkedHashMap<>(), newRow, rel.keyColumnNames());
            }
            case 'U' -> {
                requireRemaining(buf, 7, "Update('U')");
                int relId = buf.getInt();
                PgRelationMeta rel = requireRelation(ctx, relId);
                char nextTag = (char) (buf.get() & 0xFF);
                LinkedHashMap<String, Object> oldRow = new LinkedHashMap<>();
                boolean keyOnlyOld = false;
                if (nextTag == 'K' || nextTag == 'O') {
                    keyOnlyOld = (nextTag == 'K');
                    oldRow = readTupleData(buf, rel, null, keyOnlyOld);
                    requireRemaining(buf, 1, "Update('U') NewTuple Tag");
                    nextTag = (char) (buf.get() & 0xFF);
                }
                if (nextTag != 'N') {
                    throw new BusinessException("A0400", "pgoutput Update 消息缺少 'N' 新行标记（实际：" + nextTag + "）");
                }
                LinkedHashMap<String, Object> newRow = readTupleData(buf, rel, oldRow, false);
                // 若 REPLICA IDENTITY DEFAULT 未下发旧元组，将未变更的主键同步至 beforeRow 供定位
                if (oldRow.isEmpty()) {
                    for (String k : rel.keyColumnNames()) {
                        if (newRow.containsKey(k)) {
                            oldRow.put(k, newRow.get(k));
                        }
                    }
                }
                yield new PgProtocolFrame('U', ctx.lastLsn, ctx.currentXid, ctx.currentTxCommitTime,
                        relId, rel.schemaName(), rel.tableName(), "UPDATE", keyOnlyOld,
                        oldRow, newRow, rel.keyColumnNames());
            }
            case 'D' -> {
                requireRemaining(buf, 7, "Delete('D')");
                int relId = buf.getInt();
                PgRelationMeta rel = requireRelation(ctx, relId);
                char oldTag = (char) (buf.get() & 0xFF);
                if (oldTag != 'K' && oldTag != 'O') {
                    throw new BusinessException("A0400", "pgoutput Delete 消息旧元组标记非法：" + oldTag);
                }
                boolean keyOnly = (oldTag == 'K');
                LinkedHashMap<String, Object> oldRow = readTupleData(buf, rel, null, keyOnly);
                yield new PgProtocolFrame('D', ctx.lastLsn, ctx.currentXid, ctx.currentTxCommitTime,
                        relId, rel.schemaName(), rel.tableName(), "DELETE", keyOnly,
                        oldRow, new LinkedHashMap<>(), rel.keyColumnNames());
            }
            case 'C' -> {
                requireRemaining(buf, 25, "Commit('C')");
                buf.get(); // flags
                long commitLsn = buf.getLong();
                long endLsn = buf.getLong();
                long commitMicros = buf.getLong();
                ctx.lastLsn = Math.max(commitLsn, endLsn);
                Instant commitTime = pgMicrosToInstant(commitMicros);
                yield new PgProtocolFrame('C', commitLsn, ctx.currentXid, commitTime,
                        null, null, null, null, false, null, null, Collections.emptyList());
            }
            case 'O', 'Y', 'T', 'M' -> new PgProtocolFrame(tag, ctx.lastLsn, ctx.currentXid, ctx.currentTxCommitTime,
                    null, null, null, null, false, null, null, Collections.emptyList());
            default -> throw new BusinessException("A0400", "未知的 pgoutput 消息类型字节：0x"
                    + Integer.toHexString(tag & 0xFF) + " ('" + tag + "')");
        };
    }

    private static LinkedHashMap<String, Object> readTupleData(
            ByteBuffer buf,
            PgRelationMeta rel,
            Map<String, Object> fallbackOldRow,
            boolean skipNullNonKeyColumns) {
        requireRemaining(buf, 2, "TupleData colCount");
        int colCount = Short.toUnsignedInt(buf.getShort());
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();

        for (int i = 0; i < colCount; i++) {
            requireRemaining(buf, 1, "TupleData kind");
            char kind = (char) (buf.get() & 0xFF);
            PgColumnMeta colMeta = i < rel.columns().size()
                    ? rel.columns().get(i)
                    : new PgColumnMeta("col_" + (i + 1), OID_TEXT, -1, false);
            String colName = colMeta.name();

            switch (kind) {
                case 'n' -> {
                    // 在 'K'（仅 REPLICA IDENTITY 主键旧元组）模式下，非主键列均以 'n' 填充占位，不应污染键镜像
                    if (!skipNullNonKeyColumns || colMeta.replicaIdentityKey()) {
                        row.put(colName, null);
                    }
                }
                case 'u' -> {
                    if (fallbackOldRow != null && fallbackOldRow.containsKey(colName)) {
                        row.put(colName, fallbackOldRow.get(colName));
                    }
                }
                case 't' -> {
                    requireRemaining(buf, 4, "TupleData text len");
                    int valLen = buf.getInt();
                    if (valLen < 0 || valLen > buf.remaining()) {
                        throw new BusinessException("A0400", "pgoutput 文本列值长度越界：" + valLen);
                    }
                    byte[] bytes = new byte[valLen];
                    buf.get(bytes);
                    String text = new String(bytes, StandardCharsets.UTF_8);
                    row.put(colName, coercePgTextValue(text, colMeta.typeOid()));
                }
                case 'b' -> {
                    requireRemaining(buf, 4, "TupleData binary len");
                    int valLen = buf.getInt();
                    if (valLen < 0 || valLen > buf.remaining()) {
                        throw new BusinessException("A0400", "pgoutput 二进制列值长度越界：" + valLen);
                    }
                    byte[] bytes = new byte[valLen];
                    buf.get(bytes);
                    row.put(colName, decodePgBinaryValue(bytes, colMeta.typeOid()));
                }
                default -> throw new BusinessException("A0400", "非法的 pgoutput TupleData 列编码标记：" + kind);
            }
        }
        return row;
    }

    private static Object coercePgTextValue(String text, int typeOid) {
        return switch (typeOid) {
            case OID_BOOL -> "t".equalsIgnoreCase(text) || "true".equalsIgnoreCase(text) || "1".equals(text);
            case OID_INT2, OID_INT4, OID_INT8 -> {
                try {
                    yield Long.parseLong(text.trim());
                } catch (NumberFormatException e) {
                    yield text;
                }
            }
            case OID_FLOAT4, OID_FLOAT8, OID_NUMERIC -> {
                try {
                    yield new BigDecimal(text.trim());
                } catch (NumberFormatException e) {
                    yield text;
                }
            }
            case OID_BYTEA -> decodePgHexBytea(text);
            default -> text;
        };
    }

    private static Object decodePgBinaryValue(byte[] bytes, int typeOid) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        return switch (typeOid) {
            case OID_BOOL -> bytes.length > 0 && bytes[0] != 0;
            case OID_INT2 -> bytes.length == 2 ? (long) bb.getShort() : bytes;
            case OID_INT4 -> bytes.length == 4 ? (long) bb.getInt() : bytes;
            case OID_INT8 -> bytes.length == 8 ? bb.getLong() : bytes;
            case OID_FLOAT4 -> bytes.length == 4 ? BigDecimal.valueOf(bb.getFloat()) : bytes;
            case OID_FLOAT8 -> bytes.length == 8 ? BigDecimal.valueOf(bb.getDouble()) : bytes;
            case OID_BYTEA -> bytes;
            default -> new String(bytes, StandardCharsets.UTF_8);
        };
    }

    private static byte[] decodePgHexBytea(String text) {
        if (text != null && text.startsWith("\\x") && (text.length() % 2 == 0)) {
            try {
                return HexFormat.of().parseHex(text.substring(2));
            } catch (Exception ignored) {
            }
        }
        return text != null ? text.getBytes(StandardCharsets.UTF_8) : new byte[0];
    }

    // =========================================================================
    // 3. wal2json v1 / v2 事件解码器
    // =========================================================================

    @SuppressWarnings("unchecked")
    public static PgDecodeSummary decodeWal2Json(String jsonPayload) {
        if (jsonPayload == null || jsonPayload.isBlank()) {
            throw new BusinessException("A0400", "wal2json 事件内容不能为空");
        }
        String trimmed = jsonPayload.trim();
        List<Map<String, Object>> rawObjects = new ArrayList<>();

        try {
            if (trimmed.startsWith("[")) {
                rawObjects.addAll(SHARED_MAPPER.readValue(trimmed, new TypeReference<List<Map<String, Object>>>() {}));
            } else {
                try (MappingIterator<Map<String, Object>> it = SHARED_MAPPER
                        .readerFor(new TypeReference<Map<String, Object>>() {})
                        .readValues(trimmed)) {
                    while (it.hasNextValue()) {
                        rawObjects.add(it.nextValue());
                    }
                }
            }
        } catch (Exception ex) {
            throw new BusinessException("A0400", "wal2json JSON 解析失败：" + ex.getMessage());
        }

        List<UnifiedRowChange> changes = new ArrayList<>();
        String detectedFormat = "WAL2JSON_V1";
        Long lastXid = null;
        long lastLsn = 0L;

        for (Map<String, Object> obj : rawObjects) {
            if (obj == null) continue;
            if (obj.get("xid") != null) {
                lastXid = parseLongSafe(obj.get("xid"));
            }
            String lsnStr = !str(obj.get("lsn")).isEmpty() ? str(obj.get("lsn")) : str(obj.get("nextlsn"));
            if (!lsnStr.isEmpty()) {
                lastLsn = parseLsnString(lsnStr);
            }

            // wal2json v1: {"change": [ {"kind": "insert|update|delete", ...} ]}
            if (obj.get("change") instanceof List<?> v1List) {
                detectedFormat = "WAL2JSON_V1";
                for (Object cObj : v1List) {
                    if (!(cObj instanceof Map<?, ?> cm)) continue;
                    Map<String, Object> changeMap = (Map<String, Object>) cm;
                    UnifiedRowChange parsed = parseWal2JsonV1Entry(changeMap, lsnStr, lastXid);
                    if (parsed != null) {
                        changes.add(parsed);
                    }
                }
                continue;
            }

            // wal2json v2: {"action": "B|I|U|D|C", "schema": "...", "table": "...", "columns": [...], "identity": [...]}
            String action = str(obj.get("action")).toUpperCase(Locale.ROOT);
            if (!action.isEmpty()) {
                detectedFormat = "WAL2JSON_V2";
                UnifiedRowChange parsed = parseWal2JsonV2Entry(action, obj, lsnStr, lastXid);
                if (parsed != null) {
                    changes.add(parsed);
                }
            }
        }

        return new PgDecodeSummary(detectedFormat, Collections.emptyList(), changes,
                Collections.emptyMap(), lastXid, lastLsn);
    }

    @SuppressWarnings("unchecked")
    private static UnifiedRowChange parseWal2JsonV1Entry(Map<String, Object> cm, String lsn, Long xid) {
        String kind = str(cm.get("kind")).toLowerCase(Locale.ROOT);
        String op = switch (kind) {
            case "insert" -> "INSERT";
            case "update" -> "UPDATE";
            case "delete" -> "DELETE";
            default -> null;
        };
        if (op == null) return null;

        String schema = str(cm.get("schema")).isEmpty() ? "public" : validateIdent(str(cm.get("schema")), "Schema");
        String table = validateIdent(str(cm.get("table")), "表名");

        LinkedHashMap<String, Object> newCols = new LinkedHashMap<>();
        if (cm.get("columnnames") instanceof List<?> names && cm.get("columnvalues") instanceof List<?> vals) {
            int n = Math.min(names.size(), vals.size());
            for (int i = 0; i < n; i++) {
                String col = validateIdent(String.valueOf(names.get(i)), "列名");
                newCols.put(col, vals.get(i));
            }
        }

        LinkedHashMap<String, Object> oldKeysMap = new LinkedHashMap<>();
        List<String> pkCols = new ArrayList<>();
        if (cm.get("oldkeys") instanceof Map<?, ?> okRaw) {
            Map<String, Object> ok = (Map<String, Object>) okRaw;
            if (ok.get("keynames") instanceof List<?> kNames && ok.get("keyvalues") instanceof List<?> kVals) {
                int n = Math.min(kNames.size(), kVals.size());
                for (int i = 0; i < n; i++) {
                    String kCol = validateIdent(String.valueOf(kNames.get(i)), "主键列名");
                    oldKeysMap.put(kCol, kVals.get(i));
                    pkCols.add(kCol);
                }
            }
        }

        if ("INSERT".equals(op)) {
            return new UnifiedRowChange("WAL2JSON_V1", "INSERT", schema, table, pkCols,
                    new LinkedHashMap<>(), newCols, false, lsn, xid);
        }
        if ("DELETE".equals(op)) {
            boolean partial = newCols.isEmpty() && !oldKeysMap.isEmpty();
            LinkedHashMap<String, Object> before = !newCols.isEmpty() ? newCols : oldKeysMap;
            return new UnifiedRowChange("WAL2JSON_V1", "DELETE", schema, table, pkCols,
                    before, new LinkedHashMap<>(), partial, lsn, xid);
        }
        // UPDATE: v1 oldkeys 包含主键或 REPLICA IDENTITY FULL 完整旧列
        LinkedHashMap<String, Object> before = new LinkedHashMap<>(oldKeysMap);
        return new UnifiedRowChange("WAL2JSON_V1", "UPDATE", schema, table, pkCols,
                before, newCols, false, lsn, xid);
    }

    @SuppressWarnings("unchecked")
    private static UnifiedRowChange parseWal2JsonV2Entry(String action, Map<String, Object> obj, String lsn, Long xid) {
        String op = switch (action) {
            case "I" -> "INSERT";
            case "U" -> "UPDATE";
            case "D" -> "DELETE";
            default -> null;
        };
        if (op == null) return null;

        String schema = str(obj.get("schema")).isEmpty() ? "public" : validateIdent(str(obj.get("schema")), "Schema");
        String table = validateIdent(str(obj.get("table")), "表名");

        List<String> pkCols = new ArrayList<>();
        if (obj.get("pk") instanceof List<?> pkList) {
            for (Object pObj : pkList) {
                if (pObj instanceof Map<?, ?> pm) {
                    String pkName = str(pm.get("name"));
                    if (!pkName.isEmpty()) pkCols.add(validateIdent(pkName, "主键列名"));
                }
            }
        }

        LinkedHashMap<String, Object> columnsMap = new LinkedHashMap<>();
        if (obj.get("columns") instanceof List<?> colList) {
            for (Object cObj : colList) {
                if (cObj instanceof Map<?, ?> cm) {
                    String cName = validateIdent(str(cm.get("name")), "列名");
                    columnsMap.put(cName, cm.get("value"));
                }
            }
        }

        LinkedHashMap<String, Object> identityMap = new LinkedHashMap<>();
        if (obj.get("identity") instanceof List<?> idList) {
            for (Object iObj : idList) {
                if (iObj instanceof Map<?, ?> im) {
                    String iName = validateIdent(str(im.get("name")), "标识列名");
                    identityMap.put(iName, im.get("value"));
                    if (pkCols.isEmpty()) {
                        pkCols.add(iName);
                    }
                }
            }
        }

        return switch (op) {
            case "INSERT" -> new UnifiedRowChange("WAL2JSON_V2", "INSERT", schema, table, pkCols,
                    new LinkedHashMap<>(), columnsMap, false, lsn, xid);
            case "DELETE" -> {
                boolean keyOnly = columnsMap.isEmpty() && !identityMap.isEmpty();
                LinkedHashMap<String, Object> before = !columnsMap.isEmpty() ? columnsMap : identityMap;
                yield new UnifiedRowChange("WAL2JSON_V2", "DELETE", schema, table, pkCols,
                        before, new LinkedHashMap<>(), keyOnly, lsn, xid);
            }
            default -> new UnifiedRowChange("WAL2JSON_V2", "UPDATE", schema, table, pkCols,
                    identityMap, columnsMap, false, lsn, xid);
        };
    }

    // =========================================================================
    // 4. 统一跨引擎逆向闪回补偿 Undo SQL 生成器（MySQL Binlog + PG Logical）
    // =========================================================================

    public static FlashbackUndoResult generateFlashbackUndoSqlFromMysql(
            List<MysqlBinaryLogPacketDecoder.DecodedRowChange> mysqlRows,
            String defaultSchema,
            String defaultTable,
            List<String> pkColumns) {
        List<UnifiedRowChange> unified = fromMysqlDecodedRows(mysqlRows, defaultSchema, defaultTable, pkColumns);
        return generateFlashbackUndoSql(unified, "mysql", pkColumns);
    }

    public static List<UnifiedRowChange> fromMysqlDecodedRows(
            List<MysqlBinaryLogPacketDecoder.DecodedRowChange> mysqlRows,
            String defaultSchema,
            String defaultTable,
            List<String> pkColumns) {
        if (mysqlRows == null || mysqlRows.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> safePks = pkColumns != null ? pkColumns : Collections.emptyList();
        List<UnifiedRowChange> out = new ArrayList<>(mysqlRows.size());
        for (MysqlBinaryLogPacketDecoder.DecodedRowChange r : mysqlRows) {
            if (r == null) continue;
            String schema = (r.schemaName() != null && !r.schemaName().isBlank()) ? r.schemaName() : defaultSchema;
            String table = (r.tableName() != null && !r.tableName().isBlank()) ? r.tableName() : defaultTable;
            out.add(new UnifiedRowChange(
                    "MYSQL_ROW_BINLOG",
                    r.operationType(),
                    schema,
                    table,
                    safePks,
                    r.beforeRow() != null ? new LinkedHashMap<>(r.beforeRow()) : new LinkedHashMap<>(),
                    r.afterRow() != null ? new LinkedHashMap<>(r.afterRow()) : new LinkedHashMap<>(),
                    false,
                    String.valueOf(r.nextPosition()),
                    null));
        }
        return out;
    }

    /**
     * 按 LIFO 严格时间倒序将变更行序列转化为逆向补偿 Undo SQL：
     * <ul>
     *   <li>{@code INSERT -> DELETE}：按主键（无主键时按完整插入后镜像）精准删除；</li>
     *   <li>{@code DELETE -> INSERT}：按删除前完整镜像恢复写入（若仅捕获主键且缺完整列则输出风险警告）；</li>
     *   <li>{@code UPDATE -> 逆向 UPDATE}：将变更列恢复为更新前旧值，WHERE 同时绑定主键与乐观并发状态断言。</li>
     * </ul>
     */
    public static FlashbackUndoResult generateFlashbackUndoSql(
            List<UnifiedRowChange> changes,
            String dialectName,
            List<String> overridePkColumns) {
        SqlDialect dialect = SqlDialect.of(dialectName);
        if (changes == null || changes.isEmpty()) {
            return new FlashbackUndoResult(dialect.name().toLowerCase(Locale.ROOT),
                    "", Collections.emptyList(), Collections.emptyList(), 0, 0, 0, Collections.emptyList());
        }

        List<String> overridePks = new ArrayList<>();
        if (overridePkColumns != null) {
            for (String pk : overridePkColumns) {
                if (pk != null && !pk.isBlank()) {
                    overridePks.add(validateIdent(pk, "主键列"));
                }
            }
        }

        List<String> statements = new ArrayList<>(changes.size());
        List<Map<String, Object>> diffs = new ArrayList<>(changes.size());
        List<String> warnings = new ArrayList<>();
        StringBuilder script = new StringBuilder();
        script.append("-- 逆向闪回补偿脚本（LIFO 时间倒序回放，共 ").append(changes.size()).append(" 条事件）\n");

        int insertUndo = 0; // DELETE -> INSERT
        int updateUndo = 0; // UPDATE -> reverse UPDATE
        int deleteUndo = 0; // INSERT -> DELETE

        for (int idx = changes.size() - 1; idx >= 0; idx--) {
            UnifiedRowChange ch = changes.get(idx);
            if (ch == null || ch.operationType() == null) continue;
            String op = ch.operationType().trim().toUpperCase(Locale.ROOT);
            String qualifiedTable = qualifyTable(ch.schemaName(), ch.tableName(), dialect);
            List<String> effectivePks = !overridePks.isEmpty() ? overridePks
                    : (ch.primaryKeyColumns() != null ? ch.primaryKeyColumns() : Collections.emptyList());

            LinkedHashMap<String, Object> before = sanitizeRow(ch.beforeRow());
            LinkedHashMap<String, Object> after = sanitizeRow(ch.afterRow());

            switch (op) {
                case "INSERT" -> {
                    if (after.isEmpty()) {
                        warnings.add("事件 #" + (idx + 1) + " INSERT 缺少新行镜像，已跳过");
                        continue;
                    }
                    String where = buildPkAndOptimisticWhere(after, Collections.emptyMap(), effectivePks, dialect);
                    String sql = "DELETE FROM " + qualifiedTable + " WHERE " + where + ";";
                    statements.add(sql);
                    script.append(sql).append('\n');
                    deleteUndo++;
                    diffs.add(buildDiffMap(diffs.size() + 1, ch, "INSERT", before, after,
                            new ArrayList<>(after.keySet()), sql));
                }
                case "DELETE" -> {
                    if (before.isEmpty()) {
                        warnings.add("事件 #" + (idx + 1) + " DELETE 缺少删除前镜像（建议开启 REPLICA IDENTITY FULL），无法生成完整 INSERT");
                        continue;
                    }
                    if (ch.partialDeleteKeyOnly()) {
                        warnings.add("表 " + qualifiedTable + " 的 DELETE 事件仅包含 REPLICA IDENTITY 主键列，建议开启 REPLICA IDENTITY FULL 获取全部列镜像");
                    }
                    List<String> cols = new ArrayList<>(before.size());
                    List<String> vals = new ArrayList<>(before.size());
                    for (Map.Entry<String, Object> e : before.entrySet()) {
                        cols.add(dialect.quoteIdentifier(e.getKey()));
                        vals.add(SqlLiteral.of(e.getValue(), dialect));
                    }
                    String sql = "INSERT INTO " + qualifiedTable + " (" + String.join(", ", cols)
                            + ") VALUES (" + String.join(", ", vals) + ");";
                    statements.add(sql);
                    script.append(sql).append('\n');
                    insertUndo++;
                    diffs.add(buildDiffMap(diffs.size() + 1, ch, "DELETE", before, after,
                            new ArrayList<>(before.keySet()), sql));
                }
                case "UPDATE" -> {
                    if (before.isEmpty()) {
                        warnings.add("事件 #" + (idx + 1) + " UPDATE 缺少变更前旧值镜像（请检查 REPLICA IDENTITY FULL），已跳过");
                        continue;
                    }
                    List<String> setClauses = new ArrayList<>();
                    List<String> changedCols = new ArrayList<>();
                    for (Map.Entry<String, Object> e : before.entrySet()) {
                        String col = e.getKey();
                        boolean hasAfter = after.containsKey(col);
                        if (!hasAfter || !valuesEqual(e.getValue(), after.get(col))) {
                            setClauses.add(dialect.quoteIdentifier(col) + " = " + SqlLiteral.of(e.getValue(), dialect));
                            changedCols.add(col);
                        }
                    }
                    if (setClauses.isEmpty()) {
                        // 若前后镜像未区分出差异列（例如仅局部审计前镜像），恢复非主键旧列或全部旧列
                        for (Map.Entry<String, Object> e : before.entrySet()) {
                            if (!containsIgnoreCase(effectivePks, e.getKey())) {
                                setClauses.add(dialect.quoteIdentifier(e.getKey()) + " = " + SqlLiteral.of(e.getValue(), dialect));
                                changedCols.add(e.getKey());
                            }
                        }
                        if (setClauses.isEmpty()) {
                            for (Map.Entry<String, Object> e : before.entrySet()) {
                                setClauses.add(dialect.quoteIdentifier(e.getKey()) + " = " + SqlLiteral.of(e.getValue(), dialect));
                            }
                        }
                    }
                    // WHERE 子句：主键定位（若主键被改则用当前 after 主键，否则用主键）+ 乐观并发校验条件
                    String where = buildUpdateOptimisticWhere(before, after, changedCols, effectivePks, dialect);
                    String sql = "UPDATE " + qualifiedTable + " SET " + String.join(", ", setClauses)
                            + " WHERE " + where + ";";
                    statements.add(sql);
                    script.append(sql).append('\n');
                    updateUndo++;
                    diffs.add(buildDiffMap(diffs.size() + 1, ch, "UPDATE", before, after, changedCols, sql));
                }
                default -> warnings.add("忽略未识别的变更类型：" + op);
            }
        }

        return new FlashbackUndoResult(
                dialect.name().toLowerCase(Locale.ROOT),
                script.toString(),
                statements,
                diffs,
                insertUndo,
                updateUndo,
                deleteUndo,
                warnings);
    }

    private static String buildPkAndOptimisticWhere(
            Map<String, Object> targetRow,
            Map<String, Object> extraOptimistic,
            List<String> pkCols,
            SqlDialect dialect) {
        List<String> preds = new ArrayList<>();
        Set<String> usedCols = new HashSet<>();
        if (pkCols != null && !pkCols.isEmpty() && hasAllColumns(targetRow, pkCols)) {
            for (String pk : pkCols) {
                Object val = getIgnoreCase(targetRow, pk);
                String actualCol = findKeyIgnoreCase(targetRow, pk);
                preds.add(eqOrIsNull(actualCol, val, dialect));
                usedCols.add(actualCol.toLowerCase(Locale.ROOT));
            }
            for (Map.Entry<String, Object> e : extraOptimistic.entrySet()) {
                if (usedCols.add(e.getKey().toLowerCase(Locale.ROOT))) {
                    preds.add(eqOrIsNull(e.getKey(), e.getValue(), dialect));
                }
            }
            return String.join(" AND ", preds);
        }
        for (Map.Entry<String, Object> e : targetRow.entrySet()) {
            preds.add(eqOrIsNull(e.getKey(), e.getValue(), dialect));
        }
        return String.join(" AND ", preds);
    }

    private static String buildUpdateOptimisticWhere(
            Map<String, Object> before,
            Map<String, Object> after,
            List<String> changedCols,
            List<String> pkCols,
            SqlDialect dialect) {
        Map<String, Object> currentDbRow = !after.isEmpty() ? after : before;
        List<String> effectivePks = (pkCols != null && !pkCols.isEmpty()) ? pkCols : inferFallbackPk(before, after);
        List<String> preds = new ArrayList<>();
        Set<String> added = new HashSet<>();

        if (!effectivePks.isEmpty() && hasAllColumns(currentDbRow, effectivePks)) {
            for (String pk : effectivePks) {
                String actualKey = findKeyIgnoreCase(currentDbRow, pk);
                preds.add(eqOrIsNull(actualKey, currentDbRow.get(actualKey), dialect));
                added.add(actualKey.toLowerCase(Locale.ROOT));
            }
        } else if (!effectivePks.isEmpty() && hasAllColumns(before, effectivePks)) {
            for (String pk : effectivePks) {
                String actualKey = findKeyIgnoreCase(before, pk);
                preds.add(eqOrIsNull(actualKey, before.get(actualKey), dialect));
                added.add(actualKey.toLowerCase(Locale.ROOT));
            }
        }

        // 追加乐观锁校验列：若存在 after 镜像则校验变更列当前值未被二次篡改；若仅有 before 镜像则绑定其余前镜像列
        if (!after.isEmpty()) {
            for (String col : changedCols) {
                String actualKey = findKeyIgnoreCase(after, col);
                if (actualKey != null && added.add(actualKey.toLowerCase(Locale.ROOT))) {
                    preds.add(eqOrIsNull(actualKey, after.get(actualKey), dialect));
                }
            }
        } else {
            for (Map.Entry<String, Object> e : before.entrySet()) {
                if (added.add(e.getKey().toLowerCase(Locale.ROOT))) {
                    preds.add(eqOrIsNull(e.getKey(), e.getValue(), dialect));
                }
            }
        }

        if (preds.isEmpty()) {
            for (Map.Entry<String, Object> e : currentDbRow.entrySet()) {
                preds.add(eqOrIsNull(e.getKey(), e.getValue(), dialect));
            }
        }
        return String.join(" AND ", preds);
    }

    private static List<String> inferFallbackPk(Map<String, Object> before, Map<String, Object> after) {
        for (String cand : List.of("id", "pk_id")) {
            if (findKeyIgnoreCase(before, cand) != null || findKeyIgnoreCase(after, cand) != null) {
                return List.of(cand);
            }
        }
        return Collections.emptyList();
    }

    private static String eqOrIsNull(String col, Object val, SqlDialect dialect) {
        String q = dialect.quoteIdentifier(col);
        return val == null ? (q + " IS NULL") : (q + " = " + SqlLiteral.of(val, dialect));
    }

    // =========================================================================
    // 5. 二进制帧编码辅助（方便协议集成与无外部依赖确定性测试）与底层工具
    // =========================================================================

    public static byte[] encodeLengthPrefixedFrames(List<byte[]> frames) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        for (byte[] f : frames) {
            ByteBuffer lenBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(f.length);
            bos.writeBytes(lenBuf.array());
            bos.writeBytes(f);
        }
        return bos.toByteArray();
    }

    private static Map<String, Object> buildDiffMap(
            int idx,
            UnifiedRowChange ch,
            String op,
            Map<String, Object> before,
            Map<String, Object> after,
            List<String> changedCols,
            String undoSql) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eventIndex", idx);
        m.put("sourceFormat", ch.sourceFormat());
        m.put("operationType", op);
        m.put("schemaName", ch.schemaName());
        m.put("tableName", ch.tableName());
        m.put("positionOrLsn", ch.positionOrLsn());
        m.put("transactionId", ch.transactionId());
        m.put("beforeRow", before);
        m.put("afterRow", after);
        m.put("changedColumns", changedCols);
        m.put("undoSql", undoSql);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static UnifiedRowChange parseChangeMap(
            Map<String, Object> m,
            String defaultSchema,
            String defaultTable,
            List<String> defaultPks) {
        String op = str(m.get("operationType"));
        if (op.isEmpty()) op = str(m.get("op"));
        String schema = !str(m.get("schemaName")).isEmpty() ? str(m.get("schemaName"))
                : (!str(m.get("dbName")).isEmpty() ? str(m.get("dbName")) : defaultSchema);
        String table = !str(m.get("tableName")).isEmpty() ? str(m.get("tableName")) : defaultTable;
        if (!schema.isEmpty()) validateIdent(schema, "Schema");
        validateIdent(table, "表名");
        List<String> pks = m.get("primaryKeyColumns") != null
                ? parseIdentList(m.get("primaryKeyColumns"), "主键列") : defaultPks;
        LinkedHashMap<String, Object> before = m.get("beforeRow") instanceof Map<?, ?> bm
                ? sanitizeRow((Map<String, Object>) bm) : new LinkedHashMap<>();
        LinkedHashMap<String, Object> after = m.get("afterRow") instanceof Map<?, ?> am
                ? sanitizeRow((Map<String, Object>) am) : new LinkedHashMap<>();
        return new UnifiedRowChange(
                str(m.get("sourceFormat")).isEmpty() ? "UNIFIED_JSON" : str(m.get("sourceFormat")),
                op.toUpperCase(Locale.ROOT),
                schema,
                table,
                pks,
                before,
                after,
                Boolean.TRUE.equals(parseBool(m.get("partialDeleteKeyOnly"))),
                str(m.get("positionOrLsn")),
                parseLongSafe(m.get("transactionId")));
    }

    private static List<UnifiedRowChange> filterChanges(
            List<UnifiedRowChange> changes, String filterSchema, String filterTable) {
        if ((filterSchema == null || filterSchema.isEmpty()) && (filterTable == null || filterTable.isEmpty())) {
            return changes;
        }
        List<UnifiedRowChange> out = new ArrayList<>();
        for (UnifiedRowChange c : changes) {
            if (filterSchema != null && !filterSchema.isEmpty()
                    && c.schemaName() != null && !c.schemaName().isEmpty()
                    && !filterSchema.equalsIgnoreCase(c.schemaName())) {
                continue;
            }
            if (filterTable != null && !filterTable.isEmpty()
                    && c.tableName() != null && !c.tableName().isEmpty()
                    && !filterTable.equalsIgnoreCase(c.tableName())) {
                continue;
            }
            out.add(c);
        }
        return out;
    }

    private static LinkedHashMap<String, Object> sanitizeRow(Map<String, Object> raw) {
        LinkedHashMap<String, Object> clean = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<String, Object> e : raw.entrySet()) {
                clean.put(validateIdent(e.getKey(), "列名"), e.getValue());
            }
        }
        return clean;
    }

    private static String qualifyTable(String schema, String table, SqlDialect dialect) {
        String safeTable = validateIdent(table, "表名");
        if (schema != null && !schema.isBlank()) {
            return dialect.quoteIdentifier(validateIdent(schema, "Schema/库名"))
                    + "." + dialect.quoteIdentifier(safeTable);
        }
        return dialect.quoteIdentifier(safeTable);
    }

    private static boolean valuesEqual(Object a, Object b) {
        if (Objects.equals(a, b)) return true;
        if (a instanceof Number && b instanceof Number) {
            try {
                return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private static PgRelationMeta requireRelation(PgOutputDecodeContext ctx, int relId) {
        PgRelationMeta meta = ctx.relations.get(relId);
        if (meta == null) {
            throw new BusinessException("A0400", "pgoutput 收到未声明 Relation('R') 元数据的表变更帧（relId=" + relId + "）");
        }
        return meta;
    }

    private static void requireRemaining(ByteBuffer buf, int minBytes, String ctxName) {
        if (buf.remaining() < minBytes) {
            throw new BusinessException("A0400", "pgoutput [" + ctxName + "] 帧字节长度不足（需 "
                    + minBytes + "B，实际剩余 " + buf.remaining() + "B）");
        }
    }

    private static String readCString(ByteBuffer buf) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(32);
        while (buf.hasRemaining()) {
            byte b = buf.get();
            if (b == 0) {
                return bos.toString(StandardCharsets.UTF_8);
            }
            bos.write(b);
            if (bos.size() > 512) {
                throw new BusinessException("A0400", "pgoutput C-String 标识符超过 512 字节安全上限");
            }
        }
        throw new BusinessException("A0400", "pgoutput C-String 缺少 NUL (0x00) 结束符");
    }

    private static boolean isKnownPgOutputTag(byte b) {
        char c = (char) (b & 0xFF);
        return c == 'B' || c == 'R' || c == 'I' || c == 'U' || c == 'D' || c == 'C'
                || c == 'O' || c == 'Y' || c == 'T' || c == 'M' || c == 'w';
    }

    private static boolean looksLikeLengthPrefixedStream(byte[] payload) {
        if (payload.length < 5) return false;
        int firstLen = ByteBuffer.wrap(payload, 0, 4).order(ByteOrder.BIG_ENDIAN).getInt();
        if (firstLen <= 0 || firstLen > payload.length - 4) return false;
        return isKnownPgOutputTag(payload[4]);
    }

    public static Instant pgMicrosToInstant(long pgMicros) {
        long unixMicros = pgMicros + PG_EPOCH_OFFSET_MICROS;
        long epochSec = Math.floorDiv(unixMicros, 1_000_000L);
        long nanoAdj = Math.floorMod(unixMicros, 1_000_000L) * 1000L;
        return Instant.ofEpochSecond(epochSec, nanoAdj);
    }

    public static String formatLsn(long lsn) {
        if (lsn == 0L) return "0/0";
        return String.format(Locale.ROOT, "%X/%X", (int) (lsn >>> 32), (int) lsn);
    }

    public static long parseLsnString(String lsnStr) {
        if (lsnStr == null || lsnStr.isBlank()) return 0L;
        int slash = lsnStr.indexOf('/');
        if (slash <= 0 || slash >= lsnStr.length() - 1) return 0L;
        try {
            long hi = Long.parseUnsignedLong(lsnStr.substring(0, slash).trim(), 16);
            long lo = Long.parseUnsignedLong(lsnStr.substring(slash + 1).trim(), 16);
            return (hi << 32) | (lo & 0xFFFFFFFFL);
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    public static String validateIdent(String ident, String label) {
        String s = ident == null ? "" : ident.trim();
        if (!SAFE_IDENTIFIER.matcher(s).matches()) {
            throw new BusinessException("A0400", "非法" + label + "标识符 [" + ident + "]");
        }
        return s;
    }

    private static String validateOptionalIdent(String ident) {
        return (ident == null || ident.isBlank()) ? "" : validateIdent(ident, "标识符");
    }

    private static List<String> parseIdentList(Object raw, String label) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            String s = str(item);
            if (!s.isEmpty()) out.add(validateIdent(s, label));
        }
        return out;
    }

    private static boolean hasAllColumns(Map<String, Object> row, List<String> cols) {
        for (String c : cols) {
            if (findKeyIgnoreCase(row, c) == null) return false;
        }
        return true;
    }

    private static boolean containsIgnoreCase(List<String> list, String target) {
        if (list == null || target == null) return false;
        for (String s : list) {
            if (s != null && s.equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    private static String findKeyIgnoreCase(Map<String, Object> row, String target) {
        if (row == null || target == null) return null;
        if (row.containsKey(target)) return target;
        for (String k : row.keySet()) {
            if (k != null && k.equalsIgnoreCase(target)) return k;
        }
        return null;
    }

    private static Object getIgnoreCase(Map<String, Object> row, String key) {
        String k = findKeyIgnoreCase(row, key);
        return k != null ? row.get(k) : null;
    }

    private static void requireUser(SysUser user) {
        if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static Long parseLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ex) {
            throw new BusinessException("A0400", "数值参数格式非法：" + s);
        }
    }

    private static Long parseLongSafe(Object v) {
        try {
            return parseLong(v);
        } catch (Exception ex) {
            return null;
        }
    }

    private static Boolean parseBool(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        if ("1".equals(s)) return Boolean.TRUE;
        if ("0".equals(s)) return Boolean.FALSE;
        return Boolean.parseBoolean(s);
    }
}
