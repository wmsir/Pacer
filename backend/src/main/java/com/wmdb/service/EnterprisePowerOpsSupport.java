package com.wmdb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.rollback.SqlDialect;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link EnterprisePowerOpsService} 纯函数解析、敏感识别、分区 DDL 规划、数据画像、
 * 阻塞树/死锁环路分析与异构迁移评估支撑类（V18 模块化瘦身拆分）。
 */
final class EnterprisePowerOpsSupport {

    private static final ObjectMapper SHARED_JSON_MAPPER = new ObjectMapper();
    private static final Pattern SAFE_IDENTIFIER = EnterprisePowerOpsService.SAFE_IDENTIFIER;
    private static final Pattern SAFE_PHONE_SAMPLE = Pattern.compile("^(?:\\+?86[-\\s]?)?1[3-9]\\d{9}$");
    private static final Pattern SAFE_ID_CARD_SAMPLE = Pattern.compile("^[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx]$");
    private static final Pattern SAFE_BANK_CARD_SAMPLE = Pattern.compile("^\\d{13,19}$");
    private static final Pattern SAFE_EMAIL_SAMPLE = Pattern.compile("^[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,128}\\.[A-Za-z]{2,12}$");
    private static final Pattern SAFE_CN_NAME_SAMPLE = Pattern.compile("^[\\u4e00-\\u9fa5]{2,4}$");
    private static final Pattern SAFE_ADDRESS_SAMPLE = Pattern.compile(".*[省市区县].*[路街道号弄巷栋室村镇小区大厦].*");
    private static final Pattern SAFE_TOKEN_SAMPLE = Pattern.compile("^(?:eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}|sk-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16}|[A-Fa-f0-9]{32,64})$");

    private static final DateTimeFormatter FMT_YYYYMMDD = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter FMT_YYYYMM = DateTimeFormatter.ofPattern("yyyyMM");
    private static final DateTimeFormatter FMT_ISO_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private static final Pattern PG_TEST_DECODING_HEADER = Pattern.compile(
            "^table\\s+(?:([A-Za-z0-9_$]+)\\.)?([A-Za-z0-9_$]+):\\s+(INSERT|UPDATE|DELETE):\\s*(.*)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PG_TEST_DECODING_COL = Pattern.compile(
            "([A-Za-z0-9_$]+)\\[[^\\]]+\\]:(null|'(?:''|[^'])*'|-?\\d+(?:\\.\\d+)?|true|false|\\S+)");

    private EnterprisePowerOpsSupport() {
    }

    // =========================================================================
    // 1. PostgreSQL wal2json / test_decoding 逻辑变更流解析与 LIFO Undo 生成
    // =========================================================================

    static Map<String, Object> parsePostgresLogicalChanges(
            List<EnterprisePowerOpsService.PgLogicalChangeRecord> records,
            String filterSchema,
            String filterTable,
            String decoderFormat,
            List<String> pkCols) {
        SqlDialect dialect = SqlDialect.POSTGRES;
        List<EnterprisePowerOpsService.PgLogicalChangeRecord> safeRecs =
                records != null ? records : Collections.emptyList();
        List<String> safePks = pkCols != null
                ? pkCols.stream().filter(s -> s != null && !s.isBlank())
                        .map(c -> EnterprisePowerOpsService.validateIdentifier(c, "主键列")).toList()
                : Collections.emptyList();
        String fmt = decoderFormat != null ? decoderFormat.trim().toUpperCase(Locale.ROOT) : "AUTO";

        List<Map<String, Object>> chrono = new ArrayList<>();
        for (EnterprisePowerOpsService.PgLogicalChangeRecord rec : safeRecs) {
            if (rec == null || rec.data() == null || rec.data().isBlank()) continue;
            String data = rec.data().trim();
            boolean tryJson = "WAL2JSON".equals(fmt) || ("AUTO".equals(fmt) && data.startsWith("{"));
            if (tryJson) {
                parseWal2JsonPayload(data, rec.lsn(), rec.xid(), filterSchema, filterTable, chrono);
            } else {
                parseTestDecodingLine(data, rec.lsn(), rec.xid(), filterSchema, filterTable, chrono);
            }
        }

        Collections.reverse(chrono);
        List<Map<String, Object>> diffs = new ArrayList<>(chrono.size());
        StringBuilder script = new StringBuilder("-- Pacer PostgreSQL 逻辑复制槽闪回逆向补偿脚本（按事务逆序生成）\n");
        int ins = 0, upd = 0, del = 0;

        for (Map<String, Object> ev : chrono) {
            String op = String.valueOf(ev.get("op"));
            String schema = String.valueOf(ev.getOrDefault("schema", ""));
            String tbl = String.valueOf(ev.get("table"));
            @SuppressWarnings("unchecked")
            Map<String, Object> before = (Map<String, Object>) ev.get("before");
            @SuppressWarnings("unchecked")
            Map<String, Object> after = (Map<String, Object>) ev.get("after");
            String qualified = qualifyTable(schema, tbl, dialect);

            String undo;
            List<String> changed = new ArrayList<>();
            if ("DELETE".equals(op)) {
                undo = MysqlBinaryLogPacketDecoder.buildUndoInsertSql(qualified, before, dialect);
                ins++;
                changed.addAll(before.keySet());
            } else if ("INSERT".equals(op)) {
                undo = MysqlBinaryLogPacketDecoder.buildUndoDeleteSql(qualified, after, safePks, dialect);
                del++;
                changed.addAll(after.keySet());
            } else {
                for (String col : before.keySet()) {
                    if (!Objects.equals(before.get(col), after.get(col))) changed.add(col);
                }
                undo = MysqlBinaryLogPacketDecoder.buildUndoUpdateSql(qualified, before, after, safePks, dialect);
                upd++;
            }
            Map<String, Object> d = MysqlBinaryLogPacketDecoder.buildDiffItem(
                    diffs.size() + 1, op, schema, tbl, before, after, changed, undo);
            d.put("lsn", ev.get("lsn"));
            d.put("xid", ev.get("xid"));
            diffs.add(d);
            script.append(undo).append('\n');
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("dialect", "postgresql");
        res.put("diffs", diffs);
        res.put("undoScript", script.toString());
        res.put("summary", Map.of(
                "totalEvents", diffs.size(),
                "insertUndoCount", ins,
                "updateUndoCount", upd,
                "deleteUndoCount", del));
        return res;
    }

    private static void parseWal2JsonPayload(String json, String lsn, String xid,
                                             String filterSchema, String filterTable,
                                             List<Map<String, Object>> out) {
        try {
            JsonNode root = SHARED_JSON_MAPPER.readTree(json);
            if (root == null) return;
            if (root.has("change") && root.get("change").isArray()) {
                for (JsonNode c : root.get("change")) {
                    String kind = c.path("kind").asText("").toUpperCase(Locale.ROOT);
                    String schema = c.path("schema").asText("");
                    String table = c.path("table").asText("");
                    if (!matchesPgTarget(schema, table, filterSchema, filterTable)) continue;

                    LinkedHashMap<String, Object> newCols = zipJsonColumnArrays(c.get("columnnames"), c.get("columnvalues"));
                    LinkedHashMap<String, Object> oldCols = new LinkedHashMap<>();
                    if (c.has("oldkeys")) {
                        oldCols = zipJsonColumnArrays(c.get("oldkeys").get("keynames"), c.get("oldkeys").get("keyvalues"));
                    }
                    if ("INSERT".equals(kind) || "UPDATE".equals(kind) || "DELETE".equals(kind)) {
                        Map<String, Object> ev = new LinkedHashMap<>();
                        ev.put("op", kind);
                        ev.put("schema", schema);
                        ev.put("table", table);
                        ev.put("lsn", lsn);
                        ev.put("xid", xid);
                        ev.put("before", "INSERT".equals(kind) ? Collections.emptyMap() : oldCols);
                        ev.put("after", "DELETE".equals(kind) ? Collections.emptyMap() : newCols);
                        out.add(ev);
                    }
                }
                return;
            }
            String action = root.path("action").asText("").toUpperCase(Locale.ROOT);
            if ("I".equals(action) || "U".equals(action) || "D".equals(action)) {
                String op = "I".equals(action) ? "INSERT" : ("U".equals(action) ? "UPDATE" : "DELETE");
                String schema = root.path("schema").asText("");
                String table = root.path("table").asText("");
                if (!matchesPgTarget(schema, table, filterSchema, filterTable)) return;

                LinkedHashMap<String, Object> newCols = parseWal2JsonV2Cols(root.get("columns"));
                LinkedHashMap<String, Object> oldCols = parseWal2JsonV2Cols(root.get("identity"));
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("op", op);
                ev.put("schema", schema);
                ev.put("table", table);
                ev.put("lsn", lsn);
                ev.put("xid", xid);
                ev.put("before", "INSERT".equals(op) ? Collections.emptyMap() : oldCols);
                ev.put("after", "DELETE".equals(op) ? Collections.emptyMap() : newCols);
                out.add(ev);
            }
        } catch (Exception ignored) {
        }
    }

    private static LinkedHashMap<String, Object> zipJsonColumnArrays(JsonNode names, JsonNode values) {
        LinkedHashMap<String, Object> map = new LinkedHashMap<>();
        if (names == null || !names.isArray() || values == null || !values.isArray()) return map;
        int len = Math.min(names.size(), values.size());
        for (int i = 0; i < len; i++) {
            String col = names.get(i).asText("");
            if (SAFE_IDENTIFIER.matcher(col).matches()) {
                map.put(col, jsonNodeToJavaVal(values.get(i)));
            }
        }
        return map;
    }

    private static LinkedHashMap<String, Object> parseWal2JsonV2Cols(JsonNode arr) {
        LinkedHashMap<String, Object> map = new LinkedHashMap<>();
        if (arr == null || !arr.isArray()) return map;
        for (JsonNode item : arr) {
            String col = item.path("name").asText("");
            if (SAFE_IDENTIFIER.matcher(col).matches()) {
                map.put(col, jsonNodeToJavaVal(item.get("value")));
            }
        }
        return map;
    }

    private static Object jsonNodeToJavaVal(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isIntegralNumber()) return node.longValue();
        if (node.isFloatingPointNumber()) return node.decimalValue();
        if (node.isBoolean()) return node.booleanValue();
        return node.asText();
    }

    private static void parseTestDecodingLine(String line, String lsn, String xid,
                                              String filterSchema, String filterTable,
                                              List<Map<String, Object>> out) {
        Matcher hm = PG_TEST_DECODING_HEADER.matcher(line.trim());
        if (!hm.matches()) return;
        String schema = hm.group(1) != null ? hm.group(1).trim() : "public";
        String table = hm.group(2).trim();
        String op = hm.group(3).trim().toUpperCase(Locale.ROOT);
        String body = hm.group(4).trim();
        if (!matchesPgTarget(schema, table, filterSchema, filterTable)) return;

        LinkedHashMap<String, Object> before = new LinkedHashMap<>();
        LinkedHashMap<String, Object> after = new LinkedHashMap<>();

        if ("UPDATE".equals(op)) {
            int newTupleIdx = body.indexOf("new-tuple:");
            if (newTupleIdx >= 0) {
                String oldPart = body.substring(0, newTupleIdx).replace("old-key:", "").trim();
                String newPart = body.substring(newTupleIdx + "new-tuple:".length()).trim();
                before = parseTestDecodingCols(oldPart);
                after = parseTestDecodingCols(newPart);
            } else {
                after = parseTestDecodingCols(body);
                before = new LinkedHashMap<>(after);
            }
        } else if ("DELETE".equals(op)) {
            before = parseTestDecodingCols(body);
        } else {
            after = parseTestDecodingCols(body);
        }

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("op", op);
        ev.put("schema", schema);
        ev.put("table", table);
        ev.put("lsn", lsn);
        ev.put("xid", xid);
        ev.put("before", before);
        ev.put("after", after);
        out.add(ev);
    }

    private static LinkedHashMap<String, Object> parseTestDecodingCols(String segment) {
        LinkedHashMap<String, Object> cols = new LinkedHashMap<>();
        Matcher m = PG_TEST_DECODING_COL.matcher(segment);
        while (m.find()) {
            String col = m.group(1);
            String rawVal = m.group(2);
            if (!SAFE_IDENTIFIER.matcher(col).matches()) continue;
            Object val;
            if ("null".equalsIgnoreCase(rawVal)) {
                val = null;
            } else if (rawVal.startsWith("'") && rawVal.endsWith("'") && rawVal.length() >= 2) {
                val = rawVal.substring(1, rawVal.length() - 1).replace("''", "'");
            } else if (rawVal.matches("^-?\\d+$")) {
                val = Long.parseLong(rawVal);
            } else if (rawVal.matches("^-?\\d+\\.\\d+$")) {
                val = new BigDecimal(rawVal);
            } else if ("true".equalsIgnoreCase(rawVal) || "false".equalsIgnoreCase(rawVal)) {
                val = Boolean.parseBoolean(rawVal);
            } else {
                val = rawVal;
            }
            cols.put(col, val);
        }
        return cols;
    }

    private static boolean matchesPgTarget(String schema, String table, String filterSchema, String filterTable) {
        if (table == null || table.isBlank() || !SAFE_IDENTIFIER.matcher(table).matches()) return false;
        if (filterTable != null && !filterTable.isBlank() && !filterTable.equalsIgnoreCase(table)) return false;
        if (filterSchema != null && !filterSchema.isBlank() && schema != null && !schema.isBlank()
                && !"public".equalsIgnoreCase(schema) && !filterSchema.equalsIgnoreCase(schema)) {
            return false;
        }
        return true;
    }

    // =========================================================================
    // 2. 敏感字段语义与采样正则 / Luhn / 身份证校验识别
    // =========================================================================

    static boolean isValidLuhn(String raw) {
        if (raw == null) return false;
        String digits = raw.replaceAll("[\\s-]", "");
        if (!SAFE_BANK_CARD_SAMPLE.matcher(digits).matches()) {
            return false;
        }
        if (digits.chars().distinct().count() <= 1) {
            return false;
        }
        int sum = 0;
        boolean alt = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int n = digits.charAt(i) - '0';
            if (alt) {
                n *= 2;
                if (n > 9) n -= 9;
            }
            sum += n;
            alt = !alt;
        }
        return sum % 10 == 0;
    }

    static boolean isValidChinaIdCard(String raw) {
        if (raw == null) return false;
        String s = raw.trim().toUpperCase(Locale.ROOT);
        if (!SAFE_ID_CARD_SAMPLE.matcher(s).matches()) {
            return false;
        }
        int[] weights = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
        char[] checkCodes = {'1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'};
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            sum += (s.charAt(i) - '0') * weights[i];
        }
        return s.charAt(17) == checkCodes[sum % 11];
    }

    static EnterprisePowerOpsService.SensitiveClassification classifySensitiveColumn(
            String columnName,
            String dataType,
            String columnComment,
            List<String> samples) {
        String col = columnName != null ? columnName.trim().toLowerCase(Locale.ROOT) : "";
        String cmt = columnComment != null ? columnComment.trim().toLowerCase(Locale.ROOT) : "";
        String semantic = col + " " + cmt;

        String semCat = matchSemanticCategory(col, semantic);

        List<String> cleanSamples = new ArrayList<>();
        if (samples != null) {
            for (String s : samples) {
                if (s != null && !s.isBlank() && !"NULL".equalsIgnoreCase(s.trim())) {
                    cleanSamples.add(s.trim());
                }
            }
        }

        int n = cleanSamples.size();
        int phoneHits = 0, idCardHits = 0, bankHits = 0, emailHits = 0, addrHits = 0, nameHits = 0, tokenHits = 0;
        for (String v : cleanSamples) {
            if (isValidChinaIdCard(v)) idCardHits++;
            else if (SAFE_PHONE_SAMPLE.matcher(v).matches()) phoneHits++;
            else if (isValidLuhn(v)) bankHits++;
            else if (SAFE_EMAIL_SAMPLE.matcher(v).matches()) emailHits++;
            else if (SAFE_TOKEN_SAMPLE.matcher(v).matches()) tokenHits++;
            else if (SAFE_ADDRESS_SAMPLE.matcher(v).matches()) addrHits++;
            else if (SAFE_CN_NAME_SAMPLE.matcher(v).matches()) nameHits++;
        }

        String sampleCat = null;
        double sampleRatio = 0.0;
        if (n > 0) {
            if (idCardHits * 1.0 / n >= 0.4) { sampleCat = "ID_CARD"; sampleRatio = idCardHits * 1.0 / n; }
            else if (bankHits * 1.0 / n >= 0.4) { sampleCat = "BANK_CARD"; sampleRatio = bankHits * 1.0 / n; }
            else if (phoneHits * 1.0 / n >= 0.4) { sampleCat = "PHONE"; sampleRatio = phoneHits * 1.0 / n; }
            else if (emailHits * 1.0 / n >= 0.4) { sampleCat = "EMAIL"; sampleRatio = emailHits * 1.0 / n; }
            else if (tokenHits * 1.0 / n >= 0.5 && "SECRET_TOKEN".equals(semCat)) { sampleCat = "SECRET_TOKEN"; sampleRatio = tokenHits * 1.0 / n; }
            else if (addrHits * 1.0 / n >= 0.4) { sampleCat = "ADDRESS"; sampleRatio = addrHits * 1.0 / n; }
            else if (nameHits * 1.0 / n >= 0.5 && "NAME".equals(semCat)) { sampleCat = "NAME"; sampleRatio = nameHits * 1.0 / n; }
        }

        String finalCat;
        int confidence;
        String reason;
        if (sampleCat != null && sampleCat.equals(semCat)) {
            finalCat = sampleCat;
            confidence = Math.min(99, 90 + (int) Math.round(sampleRatio * 9));
            reason = "列名注释语义与样本内容双重命中";
        } else if (sampleCat != null) {
            finalCat = sampleCat;
            confidence = Math.min(95, 82 + (int) Math.round(sampleRatio * 12));
            reason = "低负载样本正则与算法校验命中 (" + Math.round(sampleRatio * 100) + "%)";
        } else if (semCat != null) {
            finalCat = semCat;
            confidence = n > 0 ? 74 : 78;
            reason = "列名/字段注释语义命中";
        } else {
            return null;
        }

        return switch (finalCat) {
            case "ID_CARD" -> new EnterprisePowerOpsService.SensitiveClassification("ID_CARD", "L4", confidence, "ID_CARD", reason);
            case "BANK_CARD" -> new EnterprisePowerOpsService.SensitiveClassification("BANK_CARD", "L4", confidence, "BANK_CARD", reason);
            case "SECRET_TOKEN" -> new EnterprisePowerOpsService.SensitiveClassification("SECRET_TOKEN", "L4", confidence, "PASSWORD", reason);
            case "PHONE" -> new EnterprisePowerOpsService.SensitiveClassification("PHONE", "L3", confidence, "PHONE", reason);
            case "ADDRESS" -> new EnterprisePowerOpsService.SensitiveClassification("ADDRESS", "L3", confidence, "ADDRESS", reason);
            case "EMAIL" -> new EnterprisePowerOpsService.SensitiveClassification("EMAIL", "L2", confidence, "EMAIL", reason);
            case "NAME" -> new EnterprisePowerOpsService.SensitiveClassification("NAME", "L2", confidence, "NAME", reason);
            default -> new EnterprisePowerOpsService.SensitiveClassification(finalCat, "L1", confidence, "PASSWORD", reason);
        };
    }

    private static String matchSemanticCategory(String col, String semantic) {
        if (col.equals("id") || col.endsWith("_id") && !col.contains("card") && !col.contains("cert") && !col.contains("identity")) {
            return null;
        }
        if (containsAny(semantic, "id_card", "idcard", "identity_no", "citizen_id", "cert_no", "id_number", "身份证")) {
            return "ID_CARD";
        }
        if (containsAny(semantic, "bank_card", "bankcard", "card_no", "bank_acct", "bank_account", "pan_no", "银行卡", "借记卡", "信用卡号")) {
            return "BANK_CARD";
        }
        if (containsAny(semantic, "password", "passwd", "pwd", "secret", "api_key", "apikey", "access_key", "private_key", "auth_token", "refresh_token", "access_token", "密码", "密钥", "秘钥", "令牌")) {
            return "SECRET_TOKEN";
        }
        if (containsAny(semantic, "mobile", "phone", "tel_no", "telephone", "cellphone", "contact_phone", "手机", "联系电话", "电话号")) {
            return "PHONE";
        }
        if (containsAny(semantic, "email", "e_mail", "mail_addr", "邮箱", "电子邮件")) {
            return "EMAIL";
        }
        if (containsAny(semantic, "address", "home_addr", "detail_addr", "shipping_addr", "住址", "家庭地址", "收货地址", "联系地址")) {
            return "ADDRESS";
        }
        if (containsAny(semantic, "real_name", "realname", "full_name", "fullname", "true_name", "cust_name", "customer_name", "contact_name", "holder_name", "姓名", "真实姓名")) {
            return "NAME";
        }
        return null;
    }

    // =========================================================================
    // 3. 分区表生命周期 DDL 规划（MySQL / PostgreSQL）
    // =========================================================================

    static Map<String, Object> planPartitionMaintenance(String dbType,
                                                        String dbName,
                                                        String tableName,
                                                        String partitionColumn,
                                                        String granularity,
                                                        int advanceCount,
                                                        int retentionCount,
                                                        boolean dropExpired,
                                                        Collection<String> existingPartitions,
                                                        LocalDate referenceDate) {
        String safeDb = EnterprisePowerOpsService.validateIdentifier(dbName, "数据库名");
        String safeTable = EnterprisePowerOpsService.validateIdentifier(tableName, "表名");
        EnterprisePowerOpsService.validateIdentifier(
                partitionColumn != null && !partitionColumn.isBlank() ? partitionColumn : "created_at", "分区列");
        String gran = normalizeGranularity(granularity);
        int adv = Math.max(1, Math.min(advanceCount, 36));
        int ret = Math.max(1, Math.min(retentionCount, 365));
        LocalDate ref = referenceDate != null ? referenceDate : LocalDate.now();
        boolean isPg = "postgresql".equalsIgnoreCase(dbType) || "postgres".equalsIgnoreCase(dbType)
                || "opengauss".equalsIgnoreCase(dbType) || "kingbase".equalsIgnoreCase(dbType);

        Set<String> existingLower = new HashSet<>();
        boolean hasPmax = false;
        String pmaxExactName = "pmax";
        if (existingPartitions != null) {
            for (String ep : existingPartitions) {
                if (ep != null && !ep.isBlank()) {
                    String lc = ep.trim().toLowerCase(Locale.ROOT);
                    existingLower.add(lc);
                    if (lc.equals("pmax") || lc.equals("p_max") || lc.equals("maxvalue")) {
                        hasPmax = true;
                        pmaxExactName = ep.trim();
                    }
                }
            }
        }

        List<Map<String, Object>> plannedPartitions = new ArrayList<>();
        List<String> createDdls = new ArrayList<>();
        List<String> skippedExisting = new ArrayList<>();

        for (int i = 0; i <= adv; i++) {
            LocalDate startDate;
            LocalDate endDate;
            String partName;

            if ("DAILY".equals(gran)) {
                startDate = ref.plusDays(i);
                endDate = startDate.plusDays(1);
                partName = "p" + startDate.format(FMT_YYYYMMDD);
            } else if ("QUARTERLY".equals(gran)) {
                int qMonth = ((ref.getMonthValue() - 1) / 3) * 3 + 1;
                startDate = LocalDate.of(ref.getYear(), qMonth, 1).plusMonths(i * 3L);
                endDate = startDate.plusMonths(3);
                int qNum = ((startDate.getMonthValue() - 1) / 3) + 1;
                partName = "p" + startDate.getYear() + "q" + qNum;
            } else {
                YearMonth ym = YearMonth.from(ref).plusMonths(i);
                startDate = ym.atDay(1);
                endDate = ym.plusMonths(1).atDay(1);
                partName = "p" + ym.format(FMT_YYYYMM);
            }

            String pgChildName = safeTable + "_" + partName;
            boolean alreadyExists = existingLower.contains(partName.toLowerCase(Locale.ROOT))
                    || existingLower.contains(pgChildName.toLowerCase(Locale.ROOT));

            Map<String, Object> slot = new LinkedHashMap<>();
            slot.put("partitionName", isPg ? pgChildName : partName);
            slot.put("rangeStart", startDate.format(FMT_ISO_DATE));
            slot.put("rangeEnd", endDate.format(FMT_ISO_DATE));
            slot.put("alreadyExists", alreadyExists);
            plannedPartitions.add(slot);

            if (alreadyExists) {
                skippedExisting.add(isPg ? pgChildName : partName);
                continue;
            }

            if (isPg) {
                createDdls.add("CREATE TABLE IF NOT EXISTS \"" + safeDb + "\".\"" + pgChildName + "\" PARTITION OF \""
                        + safeDb + "\".\"" + safeTable + "\" FOR VALUES FROM ('" + startDate.format(FMT_ISO_DATE)
                        + "') TO ('" + endDate.format(FMT_ISO_DATE) + "');");
            } else if (hasPmax) {
                String safePmax = EnterprisePowerOpsService.validateIdentifier(pmaxExactName, "兜底分区名");
                createDdls.add("ALTER TABLE `" + safeDb + "`.`" + safeTable + "` REORGANIZE PARTITION `" + safePmax
                        + "` INTO (PARTITION `" + partName + "` VALUES LESS THAN ('" + endDate.format(FMT_ISO_DATE)
                        + "'), PARTITION `" + safePmax + "` VALUES LESS THAN (MAXVALUE));");
            } else {
                createDdls.add("ALTER TABLE `" + safeDb + "`.`" + safeTable + "` ADD PARTITION (PARTITION `"
                        + partName + "` VALUES LESS THAN ('" + endDate.format(FMT_ISO_DATE) + "'));");
            }
        }

        List<String> expiredPartitions = new ArrayList<>();
        List<String> dropDdls = new ArrayList<>();
        LocalDate cutoffDate = switch (gran) {
            case "DAILY" -> ref.minusDays(ret);
            case "QUARTERLY" -> {
                int qMonth = ((ref.getMonthValue() - 1) / 3) * 3 + 1;
                yield LocalDate.of(ref.getYear(), qMonth, 1).minusMonths(ret * 3L);
            }
            default -> YearMonth.from(ref).minusMonths(ret).atDay(1);
        };

        if (existingPartitions != null) {
            for (String ep : existingPartitions) {
                if (ep == null || ep.isBlank() || !SAFE_IDENTIFIER.matcher(ep.trim()).matches()) continue;
                String cleanEp = ep.trim();
                LocalDate parsedStart = parsePartitionStartDate(cleanEp, safeTable, gran);
                if (parsedStart != null && parsedStart.isBefore(cutoffDate)) {
                    expiredPartitions.add(cleanEp);
                    if (dropExpired) {
                        if (isPg) {
                            dropDdls.add("ALTER TABLE \"" + safeDb + "\".\"" + safeTable + "\" DETACH PARTITION \"" + safeDb + "\".\"" + cleanEp + "\";");
                        } else {
                            dropDdls.add("ALTER TABLE `" + safeDb + "`.`" + safeTable + "` DROP PARTITION `" + cleanEp + "`;");
                        }
                    }
                }
            }
        }

        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("dialect", isPg ? "postgresql" : "mysql");
        plan.put("dbName", safeDb);
        plan.put("tableName", safeTable);
        plan.put("granularity", gran);
        plan.put("cutoffDate", cutoffDate.format(FMT_ISO_DATE));
        plan.put("plannedPartitions", plannedPartitions);
        plan.put("plannedCreateDdls", createDdls);
        plan.put("expiredPartitions", expiredPartitions);
        plan.put("plannedDropDdls", dropDdls);
        plan.put("skippedExistingPartitions", skippedExisting);
        return plan;
    }

    private static LocalDate parsePartitionStartDate(String partName, String tableName, String gran) {
        String s = partName.toLowerCase(Locale.ROOT);
        String tblPrefix = tableName.toLowerCase(Locale.ROOT) + "_";
        if (s.startsWith(tblPrefix)) {
            s = s.substring(tblPrefix.length());
        }
        if ("DAILY".equals(gran)) {
            Matcher m = Pattern.compile("^p(\\d{4})(\\d{2})(\\d{2})$").matcher(s);
            if (m.matches()) {
                return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            }
        } else if ("QUARTERLY".equals(gran)) {
            Matcher m = Pattern.compile("^p(\\d{4})q([1-4])$").matcher(s);
            if (m.matches()) {
                int month = (Integer.parseInt(m.group(2)) - 1) * 3 + 1;
                return LocalDate.of(Integer.parseInt(m.group(1)), month, 1);
            }
        } else {
            Matcher m = Pattern.compile("^p(\\d{4})(\\d{2})$").matcher(s);
            if (m.matches()) {
                return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), 1);
            }
        }
        return null;
    }

    static String normalizeGranularity(String raw) {
        if (raw == null || raw.isBlank()) return "MONTHLY";
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "DAILY", "MONTHLY", "QUARTERLY" -> up;
            default -> throw new BusinessException("A0400", "不支持的分区粒度：" + raw + "（仅支持 DAILY / MONTHLY / QUARTERLY）");
        };
    }

    static int toIntFlag(Object raw, int defaultVal) {
        if (raw == null) return defaultVal;
        if (raw instanceof Boolean b) return b ? 1 : 0;
        if (raw instanceof Number n) return n.intValue() != 0 ? 1 : 0;
        String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) return 1;
        if ("false".equals(s) || "0".equals(s) || "no".equals(s)) return 0;
        return defaultVal;
    }

    // =========================================================================
    // 4. 数据质量剖析与 Top-10 直方图计算
    // =========================================================================

    static Map<String, Object> computeDataProfile(List<String> columns,
                                                  List<Map<String, Object>> rows,
                                                  String sourceLabel) {
        List<String> cols = columns != null ? columns : Collections.emptyList();
        List<Map<String, Object>> data = rows != null ? rows : Collections.emptyList();
        int totalRows = data.size();

        List<Map<String, Object>> colProfiles = new ArrayList<>(cols.size());
        for (String col : cols) {
            int nullCount = 0;
            Map<String, Integer> freq = new LinkedHashMap<>();
            List<BigDecimal> numericValues = new ArrayList<>();
            List<String> stringValues = new ArrayList<>();
            int minLen = Integer.MAX_VALUE;
            int maxLen = 0;
            long totalLen = 0L;

            for (Map<String, Object> row : data) {
                Object v = row != null ? row.get(col) : null;
                if (v == null || "NULL".equals(String.valueOf(v))) {
                    nullCount++;
                    continue;
                }
                String str = String.valueOf(v);
                freq.merge(str, 1, Integer::sum);
                stringValues.add(str);
                int len = str.length();
                minLen = Math.min(minLen, len);
                maxLen = Math.max(maxLen, len);
                totalLen += len;

                BigDecimal bd = tryToBigDecimal(v);
                if (bd != null) {
                    numericValues.add(bd);
                }
            }

            int nonNullCount = totalRows - nullCount;
            int distinctCount = freq.size();
            double nullPct = totalRows > 0 ? round2((nullCount * 100.0) / totalRows) : 0.0;
            double distinctPct = nonNullCount > 0 ? round2((distinctCount * 100.0) / nonNullCount) : 0.0;

            boolean isNumeric = nonNullCount > 0 && numericValues.size() == nonNullCount;
            String inferredType = nonNullCount == 0 ? "EMPTY" : (isNumeric ? "NUMERIC" : "STRING");

            Object minVal = null;
            Object maxVal = null;
            Object avgVal = null;
            Object p50Val = null;
            Object p95Val = null;

            if (isNumeric && !numericValues.isEmpty()) {
                numericValues.sort(Comparator.naturalOrder());
                minVal = normalizeNumericResult(numericValues.get(0));
                maxVal = normalizeNumericResult(numericValues.get(numericValues.size() - 1));
                BigDecimal sum = BigDecimal.ZERO;
                for (BigDecimal bd : numericValues) sum = sum.add(bd);
                avgVal = normalizeNumericResult(sum.divide(BigDecimal.valueOf(numericValues.size()), 4, RoundingMode.HALF_UP));
                p50Val = normalizeNumericResult(percentile(numericValues, 0.50));
                p95Val = normalizeNumericResult(percentile(numericValues, 0.95));
            } else if (!stringValues.isEmpty()) {
                minVal = Collections.min(stringValues);
                maxVal = Collections.max(stringValues);
            }

            List<Map.Entry<String, Integer>> sortedFreq = new ArrayList<>(freq.entrySet());
            sortedFreq.sort((a, b) -> {
                int c = Integer.compare(b.getValue(), a.getValue());
                return c != 0 ? c : a.getKey().compareTo(b.getKey());
            });
            List<Map<String, Object>> topValues = new ArrayList<>();
            for (int i = 0; i < Math.min(10, sortedFreq.size()); i++) {
                Map.Entry<String, Integer> e = sortedFreq.get(i);
                Map<String, Object> bucket = new LinkedHashMap<>();
                bucket.put("value", e.getKey());
                bucket.put("count", e.getValue());
                bucket.put("pct", nonNullCount > 0 ? round2((e.getValue() * 100.0) / nonNullCount) : 0.0);
                topValues.add(bucket);
            }

            Map<String, Object> cp = new LinkedHashMap<>();
            cp.put("columnName", col);
            cp.put("inferredType", inferredType);
            cp.put("totalCount", totalRows);
            cp.put("nonNullCount", nonNullCount);
            cp.put("nullCount", nullCount);
            cp.put("nullPct", nullPct);
            cp.put("distinctCount", distinctCount);
            cp.put("distinctPct", distinctPct);
            cp.put("min", minVal);
            cp.put("max", maxVal);
            cp.put("avg", avgVal);
            cp.put("p50", p50Val);
            cp.put("p95", p95Val);
            cp.put("minLength", nonNullCount > 0 ? minLen : 0);
            cp.put("maxLength", nonNullCount > 0 ? maxLen : 0);
            cp.put("avgLength", nonNullCount > 0 ? round2((double) totalLen / nonNullCount) : 0.0);
            cp.put("topValues", topValues);
            colProfiles.add(cp);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sourceLabel", sourceLabel != null ? sourceLabel : "");
        out.put("sampledRows", totalRows);
        out.put("columnCount", cols.size());
        out.put("columns", colProfiles);
        return out;
    }

    private static BigDecimal percentile(List<BigDecimal> sorted, double q) {
        if (sorted.isEmpty()) return BigDecimal.ZERO;
        if (sorted.size() == 1) return sorted.get(0);
        int idx = (int) Math.ceil(q * sorted.size()) - 1;
        idx = Math.max(0, Math.min(idx, sorted.size() - 1));
        return sorted.get(idx);
    }

    // =========================================================================
    // 5. 锁等待阻塞树构建与 InnoDB 死锁环路解析
    // =========================================================================

    static Map<String, Object> buildBlockingTree(
            List<EnterprisePowerOpsService.LockWaitEdge> edges,
            Map<String, EnterprisePowerOpsService.SessionNodeInfo> sessionMap) {
        Map<String, EnterprisePowerOpsService.SessionNodeInfo> sessions =
                sessionMap != null ? sessionMap : Collections.emptyMap();
        List<EnterprisePowerOpsService.LockWaitEdge> safeEdges =
                edges != null ? edges : Collections.emptyList();

        Map<String, List<EnterprisePowerOpsService.LockWaitEdge>> childrenByParent = new LinkedHashMap<>();
        Set<String> allWaiting = new LinkedHashSet<>();
        Set<String> allBlocking = new LinkedHashSet<>();

        for (EnterprisePowerOpsService.LockWaitEdge e : safeEdges) {
            if (e == null || e.blockingSessionId() == null || e.waitingSessionId() == null) continue;
            if (e.blockingSessionId().equals(e.waitingSessionId())) continue;
            childrenByParent.computeIfAbsent(e.blockingSessionId(), k -> new ArrayList<>()).add(e);
            allBlocking.add(e.blockingSessionId());
            allWaiting.add(e.waitingSessionId());
        }

        List<String> rootIds = new ArrayList<>();
        for (String b : allBlocking) {
            if (!allWaiting.contains(b)) {
                rootIds.add(b);
            }
        }
        if (rootIds.isEmpty() && !allBlocking.isEmpty()) {
            rootIds.add(allBlocking.iterator().next());
        }

        List<Map<String, Object>> roots = new ArrayList<>();
        List<Map<String, Object>> flatNodes = new ArrayList<>();
        for (String rootId : rootIds) {
            Set<String> visitedPath = new HashSet<>();
            Map<String, Object> rootNode = buildBlockingNode(
                    rootId, null, null, null, 0, true, childrenByParent, sessions, visitedPath, flatNodes);
            roots.add(rootNode);
        }

        roots.sort((a, b) -> Integer.compare(
                ((Number) b.getOrDefault("downstreamBlockedCount", 0)).intValue(),
                ((Number) a.getOrDefault("downstreamBlockedCount", 0)).intValue()));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("rootBlockerCount", roots.size());
        res.put("totalBlockedSessions", allWaiting.size());
        res.put("roots", roots);
        res.put("flatNodes", flatNodes);
        return res;
    }

    private static Map<String, Object> buildBlockingNode(
            String sessionId,
            String parentSessionId,
            String lockMode,
            String lockedObject,
            int depth,
            boolean isRoot,
            Map<String, List<EnterprisePowerOpsService.LockWaitEdge>> childrenByParent,
            Map<String, EnterprisePowerOpsService.SessionNodeInfo> sessions,
            Set<String> visitedPath,
            List<Map<String, Object>> flatNodes) {
        EnterprisePowerOpsService.SessionNodeInfo info = sessions.getOrDefault(
                sessionId, EnterprisePowerOpsService.SessionNodeInfo.builder().sessionId(sessionId).build());
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("sessionId", sessionId);
        node.put("blockingSessionId", parentSessionId);
        node.put("depth", depth);
        node.put("isRootBlocker", isRoot);
        node.put("user", safeString(info.getUser()));
        node.put("host", safeString(info.getHost()));
        node.put("db", safeString(info.getDb()));
        node.put("command", safeString(info.getCommand()));
        node.put("state", safeString(info.getState()));
        node.put("waitSeconds", info.getWaitSeconds() != null ? info.getWaitSeconds() : 0L);
        node.put("sqlText", safeString(info.getSqlText()));
        node.put("lockMode", safeString(lockMode));
        node.put("lockedObject", safeString(lockedObject));

        List<Map<String, Object>> children = new ArrayList<>();
        Set<String> uniqueDownstream = new HashSet<>();
        visitedPath.add(sessionId);

        int flatIdx = flatNodes.size();
        flatNodes.add(node);

        List<EnterprisePowerOpsService.LockWaitEdge> outgoing =
                childrenByParent.getOrDefault(sessionId, Collections.emptyList());
        for (EnterprisePowerOpsService.LockWaitEdge edge : outgoing) {
            String childId = edge.waitingSessionId();
            if (visitedPath.contains(childId)) {
                continue;
            }
            uniqueDownstream.add(childId);
            Map<String, Object> childNode = buildBlockingNode(
                    childId, sessionId, edge.lockMode(), edge.lockedObject(),
                    depth + 1, false, childrenByParent, sessions, new HashSet<>(visitedPath), flatNodes);
            children.add(childNode);
            Object grand = childNode.get("downstreamBlockedCount");
            if (grand instanceof Number n) {
                for (int i = 0; i < n.intValue(); i++) {
                    uniqueDownstream.add(childId + "#" + i);
                }
            }
        }

        node.put("directBlockedCount", children.size());
        node.put("downstreamBlockedCount", uniqueDownstream.size());
        node.put("children", children);
        flatNodes.set(flatIdx, node);
        return node;
    }

    static List<Map<String, Object>> parseInnoDbDeadlockSection(String innodbStatusText) {
        if (innodbStatusText == null || innodbStatusText.isBlank()) {
            return Collections.emptyList();
        }
        int start = innodbStatusText.indexOf("LATEST DETECTED DEADLOCK");
        if (start < 0) {
            return Collections.emptyList();
        }
        String sub = innodbStatusText.substring(start);
        Matcher nextSection = Pattern.compile("(?m)^-{10,}\\r?\\n[A-Z][A-Z /()]+\\r?\\n-{10,}").matcher(sub);
        if (nextSection.find(40)) {
            sub = sub.substring(0, nextSection.start());
        }

        String detectedAt = "";
        Matcher tsM = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2})").matcher(sub);
        if (tsM.find()) {
            detectedAt = tsM.group(1);
        }

        String rolledBackTxn = "";
        Matcher rbM = Pattern.compile("\\*\\*\\*\\s+WE ROLL BACK TRANSACTION\\s+\\((\\d+)\\)").matcher(sub);
        if (rbM.find()) {
            rolledBackTxn = rbM.group(1);
        }

        Pattern txnStartPattern = Pattern.compile("\\*\\*\\*\\s+\\((\\d+)\\)\\s+TRANSACTION:");
        Matcher txnMatcher = txnStartPattern.matcher(sub);
        List<Integer> starts = new ArrayList<>();
        List<String> txnLabels = new ArrayList<>();
        while (txnMatcher.find()) {
            starts.add(txnMatcher.start());
            txnLabels.add(txnMatcher.group(1));
        }
        if (starts.isEmpty()) {
            return Collections.emptyList();
        }

        List<Map<String, Object>> transactions = new ArrayList<>();
        for (int i = 0; i < starts.size(); i++) {
            int sIdx = starts.get(i);
            int eIdx = (i + 1 < starts.size()) ? starts.get(i + 1) : sub.length();
            String block = sub.substring(sIdx, eIdx);
            String label = txnLabels.get(i);

            String txnId = extractFirstGroup(block, "TRANSACTION\\s+(\\d+),");
            String activeSec = extractFirstGroup(block, "ACTIVE\\s+(\\d+)\\s+sec");
            String threadId = extractFirstGroup(block, "MySQL thread id\\s+(\\d+)");
            String userHost = extractFirstGroup(block, "localhost\\s+[\\d.]+\\s+(\\S+)");
            if (userHost.isEmpty()) {
                userHost = extractFirstGroup(block, "OS thread handle [^\\n]+?\\s+([A-Za-z0-9_.-]+)\\s*$");
            }

            String sqlText = extractDeadlockSql(block);
            String waitingLock = extractDeadlockLockDetail(block, "WAITING FOR THIS LOCK TO BE GRANTED:");
            String heldLock = extractDeadlockLockDetail(block, "HOLDS THE LOCK\\(S\\):");
            String tableLocked = extractFirstGroup(waitingLock.isEmpty() ? block : waitingLock, "of table\\s+`?([^`\\s,]+`?\\.`?[^`\\s,]+)`?");

            Map<String, Object> t = new LinkedHashMap<>();
            t.put("index", label);
            t.put("transactionId", txnId);
            t.put("threadId", threadId);
            t.put("activeSeconds", activeSec.isEmpty() ? 0 : Integer.parseInt(activeSec));
            t.put("user", userHost);
            t.put("sqlText", sqlText);
            t.put("lockedTable", tableLocked.replace("`", ""));
            t.put("waitingLock", waitingLock);
            t.put("heldLock", heldLock);
            t.put("rolledBackVictim", label.equals(rolledBackTxn));
            transactions.add(t);
        }

        List<Map<String, String>> cycleEdges = new ArrayList<>();
        for (int i = 0; i < transactions.size(); i++) {
            Map<String, Object> curr = transactions.get(i);
            Map<String, Object> next = transactions.get((i + 1) % transactions.size());
            Map<String, String> ce = new LinkedHashMap<>();
            ce.put("fromTxn", "TXN(" + curr.get("index") + ")");
            ce.put("toTxn", "TXN(" + next.get("index") + ")");
            ce.put("lockDetail", String.valueOf(curr.getOrDefault("waitingLock", "")));
            cycleEdges.add(ce);
        }

        Map<String, Object> deadlock = new LinkedHashMap<>();
        deadlock.put("detectedAt", detectedAt);
        deadlock.put("rolledBackTransactionIndex", rolledBackTxn);
        deadlock.put("transactions", transactions);
        deadlock.put("cycleEdges", cycleEdges);
        deadlock.put("suggestion", "建议统一多表/多行更新时的主键加锁顺序，缩短事务持续时间，并核查是否因二级索引间隙锁扩大引发并发死锁。");
        return List.of(deadlock);
    }

    private static String extractDeadlockSql(String block) {
        int waitIdx = block.indexOf("*** (");
        int secondMarker = block.indexOf("*** (", waitIdx + 5);
        String headerPart = secondMarker > 0 ? block.substring(0, secondMarker) : block;
        String[] lines = headerPart.split("\\r?\\n");
        StringBuilder sql = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("***") || t.startsWith("TRANSACTION ")
                    || t.startsWith("mysql tables in use") || t.startsWith("LOCK WAIT")
                    || t.startsWith("MySQL thread id") || t.startsWith("Trx read view")) {
                continue;
            }
            if (sql.length() > 0) sql.append(' ');
            sql.append(t);
        }
        return sql.toString().trim();
    }

    private static String extractDeadlockLockDetail(String block, String marker) {
        int idx = block.indexOf(marker);
        if (idx < 0) return "";
        String tail = block.substring(idx + marker.length());
        int nextStar = tail.indexOf("***");
        if (nextStar > 0) tail = tail.substring(0, nextStar);
        String[] lines = tail.split("\\r?\\n");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("RECORD LOCKS") || t.startsWith("TABLE LOCK")) {
                if (sb.length() > 0) sb.append(" ; ");
                sb.append(t);
            }
        }
        return sb.toString().trim();
    }

    private static String extractFirstGroup(String text, String regex) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = Pattern.compile(regex, Pattern.MULTILINE).matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    // =========================================================================
    // 6. 异构方言迁移兼容评估与自动改写
    // =========================================================================

    static Map<String, Object> assessMigrationCompatibility(String sourceDialect,
                                                            String targetDialect,
                                                            String sqlBatch) {
        String src = normalizeMigrationDialect(sourceDialect, "oracle");
        String tgt = normalizeMigrationDialect(targetDialect, "mysql");
        String original = sqlBatch != null ? sqlBatch : "";
        String rewritten = original;

        List<Map<String, Object>> issues = new ArrayList<>();
        int autoRewrittenCount = 0;

        boolean srcOracleLike = "oracle".equals(src) || "dameng".equals(src);
        boolean srcMysqlLike = "mysql".equals(src) || "tidb".equals(src) || "oceanbase".equals(src);
        boolean srcPg = "postgresql".equals(src);

        boolean tgtMysqlLike = "mysql".equals(tgt) || "tidb".equals(tgt) || "oceanbase".equals(tgt);
        boolean tgtPg = "postgresql".equals(tgt);
        boolean tgtOracleLike = "oracle".equals(tgt) || "dameng".equals(tgt);

        if (srcOracleLike && (tgtMysqlLike || tgtPg)) {
            if (Pattern.compile("(?i)\\bVARCHAR2\\s*\\(").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bN?VARCHAR2\\s*\\(\\s*(\\d+)\\s*(?:CHAR|BYTE)?\\s*\\)", "VARCHAR($1)");
                issues.add(migrationIssue("MIG-ORA-001", "LOW", "DATA_TYPE", "VARCHAR2/NVARCHAR2 类型转换",
                        "目标方言不支持 VARCHAR2", "已自动改写为标准 VARCHAR(n)", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bNUMBER\\s*(?:\\(\\s*\\d+(?:\\s*,\\s*\\d+)?\\s*\\))?").matcher(rewritten).find()) {
                String numTarget = tgtPg ? "NUMERIC" : "DECIMAL";
                rewritten = rewritten.replaceAll("(?i)\\bNUMBER\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)", numTarget + "($1,$2)");
                rewritten = rewritten.replaceAll("(?i)\\bNUMBER\\s*\\(\\s*(\\d+)\\s*\\)", "BIGINT");
                rewritten = rewritten.replaceAll("(?i)\\bNUMBER\\b", tgtPg ? "NUMERIC" : "DECIMAL(38,10)");
                issues.add(migrationIssue("MIG-ORA-002", "LOW", "DATA_TYPE", "NUMBER 数值精度映射",
                        "源脚本使用了 Oracle NUMBER 类型", "已自动改写为目标方言 " + numTarget + " / BIGINT", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bCLOB\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bCLOB\\b", tgtPg ? "TEXT" : "LONGTEXT");
                issues.add(migrationIssue("MIG-ORA-003", "LOW", "DATA_TYPE", "CLOB 大文本类型映射",
                        "源脚本包含 CLOB 列定义", "已自动改写为 " + (tgtPg ? "TEXT" : "LONGTEXT"), true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bNVL\\s*\\(").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bNVL\\s*\\(", "COALESCE(");
                issues.add(migrationIssue("MIG-ORA-004", "LOW", "FUNCTION", "NVL 函数方言改写",
                        "源脚本使用了 NVL(a, b)", "已自动改写为跨库标准 COALESCE(a, b)", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bSYSDATE\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bSYSDATE\\b", tgtPg ? "CURRENT_TIMESTAMP" : "NOW()");
                issues.add(migrationIssue("MIG-ORA-005", "LOW", "FUNCTION", "SYSDATE 系统时间函数改写",
                        "源脚本引用 SYSDATE", "已自动改写为 " + (tgtPg ? "CURRENT_TIMESTAMP" : "NOW()"), true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bDECODE\\s*\\(").matcher(rewritten).find()) {
                String beforeDecode = rewritten;
                rewritten = rewritten.replaceAll(
                        "(?i)\\bDECODE\\s*\\(\\s*([^,()]+?)\\s*,\\s*([^,()]+?)\\s*,\\s*([^,()]+?)\\s*,\\s*([^,()]+?)\\s*\\)",
                        "CASE WHEN $1 = $2 THEN $3 ELSE $4 END");
                boolean didRewrite = !beforeDecode.equals(rewritten);
                issues.add(migrationIssue("MIG-ORA-006", didRewrite ? "MEDIUM" : "HIGH", "FUNCTION", "DECODE 条件分支函数",
                        "目标方言不原生支持 Oracle DECODE(...)",
                        didRewrite ? "已自动将四参 DECODE 改写为标准 CASE WHEN 表达式" : "多分支 DECODE 需人工改写为 CASE WHEN ... END",
                        didRewrite));
                if (didRewrite) autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bROWNUM\\b").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-ORA-007", "HIGH", "PAGINATION", "ROWNUM 分页伪列不兼容",
                        "检测到 ROWNUM 分页语法", "请改写为标准 ORDER BY ... LIMIT N OFFSET M 分页语法", false));
            }
            if (Pattern.compile("(?i)\\bCONNECT\\s+BY\\b").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-ORA-008", "BLOCKING", "SYNTAX", "CONNECT BY 层次递归查询不兼容",
                        "检测到 Oracle 专属 START WITH ... CONNECT BY 语法", "需重构为 ANSI 标准 WITH RECURSIVE 递归公用表表达式", false));
            }
            if (Pattern.compile("\\(\\+\\)").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-ORA-009", "BLOCKING", "SYNTAX", "(+) 旧式外连接语法不兼容",
                        "检测到 Oracle (+) 外连接符号", "请改写为标准 LEFT JOIN / RIGHT JOIN ... ON 语法", false));
            }
            if (tgtPg && Pattern.compile("(?i)\\bFROM\\s+DUAL\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\s+FROM\\s+DUAL\\b", "");
                issues.add(migrationIssue("MIG-ORA-010", "LOW", "SYNTAX", "FROM DUAL 伪表移除",
                        "PostgreSQL 无需 FROM DUAL 伪表", "已自动移除 FROM DUAL", true));
                autoRewrittenCount++;
            }
        }

        if (srcMysqlLike && (tgtPg || tgtOracleLike)) {
            if (rewritten.contains("`")) {
                rewritten = rewritten.replace("`", "\"");
                issues.add(migrationIssue("MIG-MYS-001", "LOW", "IDENTIFIER", "反引号标识符引用转换",
                        "源脚本使用 MySQL 反引号包裹对象名", "已自动转换为 ANSI 双引号标识符", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bAUTO_INCREMENT\\b").matcher(rewritten).find()) {
                String idClause = "dameng".equals(tgt) ? "IDENTITY(1, 1)" : "GENERATED BY DEFAULT AS IDENTITY";
                rewritten = rewritten.replaceAll("(?i)\\bAUTO_INCREMENT\\b", idClause);
                issues.add(migrationIssue("MIG-MYS-002", "MEDIUM", "DDL", "AUTO_INCREMENT 自增列改写",
                        "目标方言不支持 AUTO_INCREMENT 关键字", "已自动改写为 " + idClause, true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bTINYINT\\s*\\(\\s*1\\s*\\)").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bTINYINT\\s*\\(\\s*1\\s*\\)", tgtPg ? "BOOLEAN" : "NUMBER(1)");
                issues.add(migrationIssue("MIG-MYS-003", "LOW", "DATA_TYPE", "TINYINT(1) 布尔类型映射",
                        "目标方言无 TINYINT(1) 写法", "已自动改写为 " + (tgtPg ? "BOOLEAN" : "NUMBER(1)"), true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bDATETIME\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bDATETIME\\b", "TIMESTAMP");
                issues.add(migrationIssue("MIG-MYS-004", "LOW", "DATA_TYPE", "DATETIME 时间类型映射",
                        "目标方言建议使用 TIMESTAMP", "已自动改写为 TIMESTAMP", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\b(BIGINT|INT|INTEGER)\\s+UNSIGNED\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bBIGINT\\s+UNSIGNED\\b", tgtPg ? "NUMERIC(20,0)" : "NUMBER(20)");
                rewritten = rewritten.replaceAll("(?i)\\b(?:INT|INTEGER)\\s+UNSIGNED\\b", "BIGINT");
                issues.add(migrationIssue("MIG-MYS-005", "MEDIUM", "DATA_TYPE", "无符号整型 UNSIGNED 映射",
                        "目标方言不支持 UNSIGNED 修饰符", "已自动升宽映射为 BIGINT / NUMERIC(20,0)", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bENGINE\\s*=\\s*\\w+").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\s*ENGINE\\s*=\\s*\\w+", "")
                        .replaceAll("(?i)\\s*DEFAULT\\s+CHARSET\\s*=\\s*[A-Za-z0-9_]+", "")
                        .replaceAll("(?i)\\s*COLLATE\\s*=\\s*[A-Za-z0-9_]+", "");
                issues.add(migrationIssue("MIG-MYS-006", "LOW", "DDL", "表尾存储引擎与字符集选项剥离",
                        "目标方言不支持 ENGINE=/DEFAULT CHARSET= 表尾语法", "已自动清理表尾存储选项", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bIFNULL\\s*\\(").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bIFNULL\\s*\\(", tgtPg ? "COALESCE(" : "NVL(");
                issues.add(migrationIssue("MIG-MYS-007", "LOW", "FUNCTION", "IFNULL 空值函数映射",
                        "源脚本使用了 IFNULL", "已自动改写为 " + (tgtPg ? "COALESCE" : "NVL"), true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bON\\s+DUPLICATE\\s+KEY\\s+UPDATE\\b").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-MYS-008", "HIGH", "DML", "ON DUPLICATE KEY UPDATE 冲突更新语法",
                        "目标方言不支持 MySQL ON DUPLICATE KEY UPDATE",
                        tgtPg ? "请改写为 INSERT ... ON CONFLICT (...) DO UPDATE SET ..." : "请改写为 MERGE INTO 语法", false));
            }
            if (Pattern.compile("(?i)\\bGROUP_CONCAT\\s*\\(").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-MYS-009", "HIGH", "FUNCTION", "GROUP_CONCAT 聚合函数不兼容",
                        "目标方言无 GROUP_CONCAT 函数",
                        tgtPg ? "请改写为 STRING_AGG(expr, ',')" : "请改写为 LISTAGG(expr, ',') WITHIN GROUP (ORDER BY ...)", false));
            }
            if (Pattern.compile("(?i)\\bLIMIT\\s+(\\d+)\\s*,\\s*(\\d+)\\b").matcher(rewritten).find()) {
                if (tgtPg) {
                    rewritten = rewritten.replaceAll("(?i)\\bLIMIT\\s+(\\d+)\\s*,\\s*(\\d+)\\b", "LIMIT $2 OFFSET $1");
                    issues.add(migrationIssue("MIG-MYS-010", "LOW", "PAGINATION", "LIMIT offset, count 语法改写",
                            "PostgreSQL 使用 LIMIT count OFFSET offset", "已自动改写为标准 LIMIT ... OFFSET ...", true));
                    autoRewrittenCount++;
                } else {
                    issues.add(migrationIssue("MIG-MYS-010", "HIGH", "PAGINATION", "LIMIT offset, count 分页不兼容",
                            "目标方言不支持 LIMIT offset, count", "请改写为 OFFSET N ROWS FETCH NEXT M ROWS ONLY", false));
                }
            }
        }

        if ("mysql".equals(src) && ("tidb".equals(tgt) || "oceanbase".equals(tgt))) {
            if (Pattern.compile("(?i)\\bENGINE\\s*=\\s*MyISAM\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bENGINE\\s*=\\s*MyISAM\\b", "ENGINE=InnoDB");
                issues.add(migrationIssue("MIG-DIST-001", "MEDIUM", "ENGINE", "MyISAM 存储引擎不兼容",
                        "分布式数据库不支持非事务 MyISAM 引擎", "已自动改写为 ENGINE=InnoDB", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bCREATE\\s+(?:TRIGGER|PROCEDURE|FUNCTION)\\b").matcher(rewritten).find() && "tidb".equals(tgt)) {
                issues.add(migrationIssue("MIG-DIST-002", "BLOCKING", "OBJECT", "存储过程与触发器受限",
                        "TiDB 不支持触发器与存储过程对象", "请将触发器或存储过程逻辑下沉至应用服务层实现", false));
            }
            if (Pattern.compile("(?i)\\bFULLTEXT\\s+(?:INDEX|KEY)\\b").matcher(rewritten).find() && "tidb".equals(tgt)) {
                issues.add(migrationIssue("MIG-DIST-003", "HIGH", "INDEX", "全文索引 FULLTEXT 兼容差异",
                        "目标分布式版本对原生 FULLTEXT 索引存在限制", "建议评估外部搜索引擎或向量/倒排扩展方案", false));
            }
        }

        if (srcPg && tgtMysqlLike) {
            if (Pattern.compile("(?i)\\bBIGSERIAL\\b").matcher(rewritten).find()
                    || Pattern.compile("(?i)\\bSERIAL\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bBIGSERIAL\\b", "BIGINT AUTO_INCREMENT")
                        .replaceAll("(?i)\\bSERIAL\\b", "INT AUTO_INCREMENT");
                issues.add(migrationIssue("MIG-PG-001", "LOW", "DDL", "SERIAL / BIGSERIAL 自增序列映射",
                        "目标方言不支持 SERIAL 伪类型", "已自动改写为 INT/BIGINT AUTO_INCREMENT", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bJSONB\\b").matcher(rewritten).find()) {
                rewritten = rewritten.replaceAll("(?i)\\bJSONB\\b", "JSON");
                issues.add(migrationIssue("MIG-PG-002", "LOW", "DATA_TYPE", "JSONB 类型转换",
                        "目标方言使用 JSON 类型", "已自动改写为 JSON", true));
                autoRewrittenCount++;
            }
            if (Pattern.compile("(?i)\\bRETURNING\\b").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-PG-003", "BLOCKING", "DML", "DML RETURNING 子句不兼容",
                        "MySQL/TiDB 不支持 INSERT/UPDATE ... RETURNING", "需拆分为 DML 写入后通过主键回查", false));
            }
            if (Pattern.compile("(?i)\\bILIKE\\b").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-PG-004", "MEDIUM", "SYNTAX", "ILIKE 忽略大小写匹配语法",
                        "目标方言无 ILIKE 运算符", "请改写为 LOWER(col) LIKE LOWER(...) 或使用不区分大小写排序规则", false));
            }
            if (Pattern.compile("::[A-Za-z_]+").matcher(rewritten).find()) {
                issues.add(migrationIssue("MIG-PG-005", "MEDIUM", "SYNTAX", ":: 双冒号类型强转语法",
                        "目标方言不支持 PostgreSQL ::type 写法", "请改写为标准 CAST(expr AS type)", false));
            }
        }

        int score = 100;
        int blockingCount = 0;
        for (Map<String, Object> issue : issues) {
            String sev = String.valueOf(issue.get("severity"));
            boolean rewrittenFlag = Boolean.TRUE.equals(issue.get("autoRewritten"));
            if ("BLOCKING".equals(sev)) {
                blockingCount++;
                score -= 18;
            } else if ("HIGH".equals(sev)) {
                score -= rewrittenFlag ? 4 : 10;
            } else if ("MEDIUM".equals(sev)) {
                score -= rewrittenFlag ? 2 : 6;
            } else {
                score -= rewrittenFlag ? 1 : 3;
            }
        }
        score = Math.max(0, Math.min(100, score));
        String grade = score >= 90 ? "A" : (score >= 75 ? "B" : (score >= 60 ? "C" : "D"));
        String level = score >= 85 ? "HIGH" : (score >= 65 ? "MEDIUM" : "LOW");

        int stmtCount = 0;
        for (String part : original.split(";")) {
            if (!part.trim().isEmpty()) stmtCount++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sourceDialect", src);
        out.put("targetDialect", tgt);
        out.put("score", score);
        out.put("grade", grade);
        out.put("compatibilityLevel", level);
        out.put("statementCount", Math.max(1, stmtCount));
        out.put("issueCount", issues.size());
        out.put("blockingCount", blockingCount);
        out.put("autoRewrittenCount", autoRewrittenCount);
        out.put("issues", issues);
        out.put("originalSql", original);
        out.put("rewrittenSql", rewritten);
        return out;
    }

    private static Map<String, Object> migrationIssue(String code, String severity, String category,
                                                      String title, String detail, String suggestion, boolean autoRewritten) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ruleCode", code);
        m.put("severity", severity);
        m.put("category", category);
        m.put("title", title);
        m.put("detail", detail);
        m.put("suggestion", suggestion);
        m.put("autoRewritten", autoRewritten);
        return m;
    }

    static String normalizeMigrationDialect(String raw, String defaultVal) {
        if (raw == null || raw.isBlank()) return defaultVal;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "pg", "postgres", "postgresql", "opengauss", "kingbase" -> "postgresql";
            case "oracle" -> "oracle";
            case "dm", "dameng" -> "dameng";
            case "tidb" -> "tidb";
            case "oceanbase", "ob" -> "oceanbase";
            default -> "mysql";
        };
    }

    // =========================================================================
    // 公共微型工具
    // =========================================================================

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

    private static BigDecimal tryToBigDecimal(Object v) {
        if (v == null || v instanceof Boolean) return null;
        if (v instanceof BigDecimal bd) return bd;
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return null;
            return new BigDecimal(n.toString());
        }
        if (v instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.matches("^-?\\d+(?:\\.\\d+)?$")) {
                try {
                    return new BigDecimal(trimmed);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    private static Number normalizeNumericResult(BigDecimal bd) {
        BigDecimal stripped = bd.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            try {
                return stripped.longValueExact();
            } catch (ArithmeticException ignored) {
                return stripped;
            }
        }
        return stripped.doubleValue();
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }

    private static String safeString(String s) {
        return s == null ? "" : s.trim();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
