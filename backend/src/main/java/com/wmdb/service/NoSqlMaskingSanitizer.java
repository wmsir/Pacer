package com.wmdb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.SqlQueryResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ClickHouse / MongoDB / Redis 统一结果脱敏兜底引擎（P1）
 * <p>
 * 1. 对齐关系型脱敏规则：按列名/JSON 字段键名匹配已配置的 {@link DataMaskingRule}；
 * 2. 递归遍历文档与嵌套 JSON 字符串（MongoDB Document、Redis GET/HGETALL、ClickHouse JSON 列）；
 * 3. 对敏感键名及高敏正则模式（中国大陆手机号、18 位身份证号、通过 Luhn 校验的银行卡号、邮箱、PEM 私钥与 API Token）执行二次兜底脱敏。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NoSqlMaskingSanitizer {

    private static final int MAX_JSON_DEPTH = 12;

    private static final Pattern PHONE_PATTERN = Pattern.compile("(?<!\\d)(1[3-9]\\d{9})(?!\\d)");
    private static final Pattern ID_CARD_PATTERN = Pattern.compile("(?<![0-9A-Za-z])([1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[0-9Xx])(?![0-9A-Za-z])");
    private static final Pattern BANK_CARD_CANDIDATE = Pattern.compile("(?<!\\d)([1-9]\\d{15,18})(?!\\d)");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("\\b([A-Za-z0-9._%+-]{1,64})@([A-Za-z0-9.-]+\\.[A-Za-z]{2,})\\b");
    private static final Pattern PEM_KEY_PATTERN = Pattern.compile("(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern SECRET_TOKEN_PATTERN = Pattern.compile("\\b(?:sk-[A-Za-z0-9_\\-]{12,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16})\\b");
    private static final Pattern JWT_TOKEN_PATTERN = Pattern.compile("\\beyJ[A-Za-z0-9_\\-]{6,}\\.[A-Za-z0-9_\\-]{6,}\\.[A-Za-z0-9_\\-]{6,}\\b");
    private static final Pattern URI_PASSWORD_PATTERN = Pattern.compile("([a-zA-Z][a-zA-Z0-9+.\\-]{1,24}://[^:/@\\s]{1,128}:)([^@\\s/]{1,256})@");

    private final ObjectMapper objectMapper;
    private final MaskingEngine maskingEngine;

    public SqlQueryResult sanitizeResult(SqlQueryResult result, List<DataMaskingRule> activeRules) {
        if (result == null || result.getRows() == null || result.getRows().isEmpty()) {
            return result;
        }
        Map<String, DataMaskingRule> ruleByCol = indexRulesByColumn(activeRules);
        Map<String, String> maskedCols = result.getMaskedColumns() != null
                ? new LinkedHashMap<>(result.getMaskedColumns())
                : new LinkedHashMap<>();

        for (Map<String, Object> row : result.getRows()) {
            if (row == null) continue;
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                String col = entry.getKey();
                Object val = entry.getValue();
                if (val == null) continue;
                String raw = String.valueOf(val);
                if (raw.isEmpty() || "NULL".equals(raw)) continue;

                SanitizeOutcome outcome = sanitizeCell(col, raw, ruleByCol, 0);
                if (outcome.changed()) {
                    entry.setValue(outcome.value());
                    maskedCols.putIfAbsent(col, outcome.label());
                }
            }
        }
        result.setMaskedColumns(maskedCols);
        return result;
    }

    private SanitizeOutcome sanitizeCell(String keyOrCol, String raw,
                                         Map<String, DataMaskingRule> ruleByCol, int depth) {
        String normKey = normalizeKey(keyOrCol);
        DataMaskingRule explicitRule = ruleByCol.get(normKey);
        if (explicitRule != null) {
            String masked = maskingEngine.mask(raw, explicitRule.getRuleType(),
                    explicitRule.getCustomRegex(), explicitRule.getCustomReplacement());
            return new SanitizeOutcome(masked, !masked.equals(raw), "规则脱敏(" + explicitRule.getRuleType() + ")");
        }

        // 若单元格内容是 JSON 对象或数组字符串，递归按字段键名 + 正则扫描脱敏
        String trimmed = raw.trim();
        if (depth < MAX_JSON_DEPTH
                && ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]")))) {
            try {
                JsonNode node = objectMapper.readTree(trimmed);
                if (node != null && (node.isObject() || node.isArray())) {
                    boolean[] mutated = {false};
                    JsonNode sanitized = sanitizeJsonNode(keyOrCol, node, ruleByCol, depth + 1, mutated);
                    if (mutated[0]) {
                        return new SanitizeOutcome(objectMapper.writeValueAsString(sanitized), true, "JSON 深度脱敏");
                    }
                    return new SanitizeOutcome(raw, false, "");
                }
            } catch (Exception ignored) {
                // 非合法 JSON，继续按普通字符串扫描
            }
        }

        // 1. 按敏感键名脱敏
        String byKey = maskBySensitiveKeyName(normKey, raw);
        if (byKey != null && !byKey.equals(raw)) {
            return new SanitizeOutcome(byKey, true, "敏感字段自动脱敏");
        }

        // 2. 正则兜底扫描高敏凭据/PII
        String byRegex = maskSensitivePatternsInText(raw);
        if (!byRegex.equals(raw)) {
            return new SanitizeOutcome(byRegex, true, "高敏模式兜底脱敏");
        }
        return new SanitizeOutcome(raw, false, "");
    }

    private JsonNode sanitizeJsonNode(String parentKey, JsonNode node,
                                      Map<String, DataMaskingRule> ruleByCol, int depth, boolean[] mutated) {
        if (node == null || depth > MAX_JSON_DEPTH) {
            return node;
        }
        if (node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            Iterator<Map.Entry<String, JsonNode>> it = obj.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> field = it.next();
                String fieldName = field.getKey();
                JsonNode child = field.getValue();
                if (child == null || child.isNull()) continue;
                if (child.isTextual()) {
                    SanitizeOutcome res = sanitizeCell(fieldName, child.asText(), ruleByCol, depth + 1);
                    if (res.changed()) {
                        field.setValue(TextNode.valueOf(res.value()));
                        mutated[0] = true;
                    }
                } else if (child.isNumber()) {
                    String norm = normalizeKey(fieldName);
                    if (ruleByCol.containsKey(norm) || isSensitiveKey(norm)) {
                        SanitizeOutcome res = sanitizeCell(fieldName, child.asText(), ruleByCol, depth + 1);
                        if (res.changed()) {
                            field.setValue(TextNode.valueOf(res.value()));
                            mutated[0] = true;
                        }
                    }
                } else if (child.isObject() || child.isArray()) {
                    sanitizeJsonNode(fieldName, child, ruleByCol, depth + 1, mutated);
                }
            }
            return obj;
        }
        if (node.isArray()) {
            ArrayNode arr = (ArrayNode) node;
            for (int i = 0; i < arr.size(); i++) {
                JsonNode item = arr.get(i);
                if (item == null || item.isNull()) continue;
                if (item.isTextual()) {
                    SanitizeOutcome res = sanitizeCell(parentKey, item.asText(), ruleByCol, depth + 1);
                    if (res.changed()) {
                        arr.set(i, TextNode.valueOf(res.value()));
                        mutated[0] = true;
                    }
                } else if (item.isObject() || item.isArray()) {
                    sanitizeJsonNode(parentKey, item, ruleByCol, depth + 1, mutated);
                }
            }
            return arr;
        }
        return node;
    }

    private String maskBySensitiveKeyName(String normKey, String raw) {
        if (normKey.isEmpty()) return null;
        if (normKey.contains("password") || normKey.contains("passwd") || normKey.contains("secret")
                || normKey.contains("private_key") || normKey.contains("access_key") || normKey.contains("token")) {
            return "[REDACTED_SECRET]";
        }
        if (normKey.contains("phone") || normKey.contains("mobile") || normKey.contains("tel") || normKey.contains("shouji")) {
            return maskingEngine.mask(raw, "PHONE", null, null);
        }
        if (normKey.contains("id_card") || normKey.contains("idcard") || normKey.contains("identity") || normKey.contains("cert_no")) {
            return maskingEngine.mask(raw, "ID_CARD", null, null);
        }
        if (normKey.contains("email") || normKey.contains("mail")) {
            return maskingEngine.mask(raw, "EMAIL", null, null);
        }
        if (normKey.contains("bank_card") || normKey.contains("card_no") || normKey.contains("credit_card")) {
            return maskingEngine.mask(raw, "BANK_CARD", null, null);
        }
        return null;
    }

    private static boolean isSensitiveKey(String normKey) {
        if (normKey == null || normKey.isEmpty()) return false;
        return normKey.contains("phone") || normKey.contains("mobile") || normKey.contains("tel") || normKey.contains("shouji")
                || normKey.contains("id_card") || normKey.contains("idcard") || normKey.contains("identity") || normKey.contains("cert_no")
                || normKey.contains("bank_card") || normKey.contains("card_no") || normKey.contains("credit_card")
                || normKey.contains("password") || normKey.contains("passwd") || normKey.contains("secret")
                || normKey.contains("private_key") || normKey.contains("access_key") || normKey.contains("token");
    }

    public static String maskSensitivePatternsInText(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        String out = PEM_KEY_PATTERN.matcher(input).replaceAll("[REDACTED_PRIVATE_KEY]");
        out = URI_PASSWORD_PATTERN.matcher(out).replaceAll("$1[REDACTED_SECRET]@");
        out = JWT_TOKEN_PATTERN.matcher(out).replaceAll("[REDACTED_JWT]");
        out = SECRET_TOKEN_PATTERN.matcher(out).replaceAll("[REDACTED_SECRET]");
        out = ID_CARD_PATTERN.matcher(out).replaceAll(mr -> {
            String g = mr.group(1);
            return g.substring(0, 4) + "**********" + g.substring(g.length() - 4);
        });
        out = replaceBankCardsWithLuhn(out);
        out = PHONE_PATTERN.matcher(out).replaceAll(mr -> {
            String g = mr.group(1);
            return g.substring(0, 3) + "****" + g.substring(7);
        });
        out = EMAIL_PATTERN.matcher(out).replaceAll(mr -> {
            String local = mr.group(1);
            String domain = mr.group(2);
            String prefix = local.length() <= 2 ? local.substring(0, 1) : local.substring(0, 2);
            return Matcher.quoteReplacement(prefix + "***@" + domain);
        });
        return out;
    }

    private static String replaceBankCardsWithLuhn(String text) {
        Matcher m = BANK_CARD_CANDIDATE.matcher(text);
        StringBuffer sb = new StringBuffer();
        boolean found = false;
        while (m.find()) {
            String digits = m.group(1);
            if (passesLuhnCheck(digits)) {
                found = true;
                String masked = digits.substring(0, 4) + "********" + digits.substring(digits.length() - 4);
                m.appendReplacement(sb, Matcher.quoteReplacement(masked));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            }
        }
        if (!found) {
            return text;
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public static boolean passesLuhnCheck(String digits) {
        if (digits == null || digits.length() < 16 || digits.length() > 19) {
            return false;
        }
        int sum = 0;
        boolean alternate = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') return false;
            int n = c - '0';
            if (alternate) {
                n *= 2;
                if (n > 9) n -= 9;
            }
            sum += n;
            alternate = !alternate;
        }
        return (sum % 10) == 0;
    }

    private static Map<String, DataMaskingRule> indexRulesByColumn(List<DataMaskingRule> rules) {
        Map<String, DataMaskingRule> map = new LinkedHashMap<>();
        if (rules == null) return map;
        for (DataMaskingRule r : rules) {
            if (r == null || r.getColumnName() == null) continue;
            if (r.getStatus() != null && r.getStatus() != 1) continue;
            String col = normalizeKey(r.getColumnName());
            if (!col.isEmpty() && !"*".equals(col)) {
                map.putIfAbsent(col, r);
            }
        }
        return map;
    }

    private static String normalizeKey(String raw) {
        if (raw == null) return "";
        return raw.trim().replace("`", "").replace("\"", "").toLowerCase(Locale.ROOT);
    }

    private record SanitizeOutcome(String value, boolean changed, String label) {}
}
