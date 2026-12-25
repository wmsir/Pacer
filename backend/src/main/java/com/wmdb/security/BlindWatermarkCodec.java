package com.wmdb.security;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 零宽字符不可见盲水印编解码器（P2 泄密溯源）
 * <p>
 * 编码协议（与前端盲水印工具严格按位对齐）：
 * - 起始定界符：{@code \u200D\uFEFF}
 * - 比特 0：{@code \u200B}，比特 1：{@code \u200C}（UTF-8 字节按每字节 MSB 优先逐位编码）
 * - 结束定界符：{@code \uFEFF\u200D}
 * - 载荷格式：{@code v1|<username>|<tenantId>|<epochSec>|<sourceTag>|<crc8Hex>}
 * - 校验算法：CRC-8（多项式 0x07，初值 0x00），覆盖 {@code v1|<username>|<tenantId>|<epochSec>|<sourceTag>} 的 UTF-8 字节。
 * </p>
 */
public final class BlindWatermarkCodec {

    public static final String PROTOCOL_VERSION = "v1";
    public static final char BIT_ZERO = '\u200B';
    public static final char BIT_ONE = '\u200C';
    public static final String START_SENTINEL = "\u200D\uFEFF";
    public static final String END_SENTINEL = "\uFEFF\u200D";

    private static final int MAX_PAYLOAD_BYTES = 4096;
    private static final Pattern FRAMED_WATERMARK_PATTERN = Pattern.compile(
            "\u200D\uFEFF[\u200B\u200C]*\uFEFF\u200D"
    );

    private BlindWatermarkCodec() {
    }

    /**
     * 将溯源元信息编码为纯零宽字符不可见盲水印串。
     */
    public static String encodeInvisible(String username, String tenantId, long epochSec, String sourceTag) {
        String payload = buildCanonicalPayload(username, tenantId, epochSec, sourceTag);
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(START_SENTINEL.length() + bytes.length * 8 + END_SENTINEL.length());
        sb.append(START_SENTINEL);
        for (byte b : bytes) {
            for (int bit = 7; bit >= 0; bit--) {
                sb.append(((b >> bit) & 1) == 1 ? BIT_ONE : BIT_ZERO);
            }
        }
        sb.append(END_SENTINEL);
        return sb.toString();
    }

    /**
     * 将不可见盲水印无感嵌入可见文本中，不改变视觉呈现与 CSV 列边界。
     * <p>
     * 在首个非 BOM 码点之后插入水印：既避免拆断代理对（如生僻汉字/表情符号），
     * 又能保留 CSV 起始双引号、注释符 {@code #} 及 UTF-8 BOM 的原有语义。
     * </p>
     */
    public static String embedInText(String visibleText, String username, String tenantId, long epochSec, String sourceTag) {
        String watermark = encodeInvisible(username, tenantId, epochSec, sourceTag);
        if (visibleText == null || visibleText.isEmpty()) {
            return watermark;
        }
        int startIdx = 0;
        if (visibleText.charAt(0) == '\uFEFF') {
            startIdx = 1;
        }
        if (startIdx >= visibleText.length()) {
            return visibleText + watermark;
        }
        int insertPos = Character.offsetByCodePoints(visibleText, startIdx, 1);
        return visibleText.substring(0, insertPos) + watermark + visibleText.substring(insertPos);
    }

    /**
     * 从疑似泄露文本（复制表格片段、CSV 行或整份文件内容）中提取并验证首个合法的盲水印载荷。
     */
    public static Optional<WatermarkPayload> decode(String suspectText) {
        List<WatermarkPayload> payloads = decodeAll(suspectText);
        return payloads.isEmpty() ? Optional.empty() : Optional.of(payloads.get(0));
    }

    /**
     * 提取并验证文本中所有合法的盲水印载荷（跳过截断或 CRC-8 校验失败的篡改片段）。
     */
    public static List<WatermarkPayload> decodeAll(String suspectText) {
        if (suspectText == null || suspectText.isEmpty()) {
            return Collections.emptyList();
        }
        List<WatermarkPayload> results = new ArrayList<>();
        int searchFrom = 0;
        int len = suspectText.length();

        while (searchFrom < len) {
            int startIdx = suspectText.indexOf(START_SENTINEL, searchFrom);
            if (startIdx < 0) {
                break;
            }
            int bitsStart = startIdx + START_SENTINEL.length();
            int endIdx = suspectText.indexOf(END_SENTINEL, bitsStart);
            if (endIdx < 0) {
                break;
            }

            // 若两定界符之间还夹杂另一个起始定界符，说明前段被截断，跳至较近的起始定界符重试
            int nestedStart = suspectText.indexOf(START_SENTINEL, bitsStart);
            if (nestedStart >= 0 && nestedStart < endIdx) {
                searchFrom = nestedStart;
                continue;
            }

            String bitSegment = suspectText.substring(bitsStart, endIdx);
            Optional<WatermarkPayload> parsed = decodeBitSegment(bitSegment);
            parsed.ifPresent(results::add);

            searchFrom = endIdx + END_SENTINEL.length();
        }
        return results;
    }

    /**
     * 剥离文本中的全部盲水印帧，还原原始可见文本（保留合法的前导 UTF-8 BOM）。
     */
    public static String strip(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        return FRAMED_WATERMARK_PATTERN.matcher(text).replaceAll("");
    }

    /**
     * 计算当前盲水印元数据对应的短 SHA-256 十六进制指纹（16 位小写十六进制）。
     */
    public static String fingerprint(String username, String tenantId, long epochSec, String sourceTag) {
        String canonical = buildCanonicalPayload(username, tenantId, epochSec, sourceTag);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8 && i < digest.length; i++) {
                sb.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
                sb.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.format("%08x", canonical.hashCode());
        }
    }

    /**
     * CRC-8（多项式 0x07，初值 0x00，高位优先）。
     */
    public static int crc8(byte[] data) {
        int crc = 0x00;
        if (data == null) {
            return crc;
        }
        for (byte b : data) {
            crc ^= (b & 0xFF);
            for (int i = 0; i < 8; i++) {
                if ((crc & 0x80) != 0) {
                    crc = ((crc << 1) ^ 0x07) & 0xFF;
                } else {
                    crc = (crc << 1) & 0xFF;
                }
            }
        }
        return crc & 0xFF;
    }

    public static String crc8Hex(String body) {
        byte[] bytes = body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
        return String.format(Locale.ROOT, "%02x", crc8(bytes));
    }

    private static String buildCanonicalPayload(String username, String tenantId, long epochSec, String sourceTag) {
        String safeUser = sanitizeField(username, "unknown");
        String safeTenant = sanitizeField(tenantId, "1");
        String safeTag = sanitizeField(sourceTag, "query");
        String body = PROTOCOL_VERSION + "|" + safeUser + "|" + safeTenant + "|" + epochSec + "|" + safeTag;
        return body + "|" + crc8Hex(body);
    }

    private static Optional<WatermarkPayload> decodeBitSegment(String bitSegment) {
        if (bitSegment == null || bitSegment.isEmpty()) {
            return Optional.empty();
        }
        int bitCount = bitSegment.length();
        if (bitCount % 8 != 0) {
            return Optional.empty();
        }
        int byteCount = bitCount / 8;
        if (byteCount == 0 || byteCount > MAX_PAYLOAD_BYTES) {
            return Optional.empty();
        }

        byte[] bytes = new byte[byteCount];
        for (int i = 0; i < byteCount; i++) {
            int val = 0;
            for (int b = 0; b < 8; b++) {
                char c = bitSegment.charAt(i * 8 + b);
                if (c == BIT_ZERO) {
                    val = (val << 1);
                } else if (c == BIT_ONE) {
                    val = (val << 1) | 1;
                } else {
                    return Optional.empty();
                }
            }
            bytes[i] = (byte) val;
        }

        String decoded;
        try {
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return Optional.empty();
        }
        String[] parts = decoded.split("\\|", -1);
        if (parts.length != 6) {
            return Optional.empty();
        }

        String version = parts[0];
        String username = parts[1];
        String tenantId = parts[2];
        String epochSecStr = parts[3];
        String sourceTag = parts[4];
        String crcHex = parts[5];

        if (!PROTOCOL_VERSION.equals(version)) {
            return Optional.empty();
        }
        if (crcHex == null || !crcHex.matches("[0-9a-fA-F]{2}")) {
            return Optional.empty();
        }

        long epochSec;
        try {
            epochSec = Long.parseLong(epochSecStr);
            if (epochSec < 0L) {
                return Optional.empty();
            }
        } catch (NumberFormatException e) {
            return Optional.empty();
        }

        String body = version + "|" + username + "|" + tenantId + "|" + epochSecStr + "|" + sourceTag;
        String expectedCrc = crc8Hex(body);
        if (!expectedCrc.equalsIgnoreCase(crcHex)) {
            return Optional.empty();
        }

        return Optional.of(WatermarkPayload.builder()
                .version(version)
                .username(username)
                .tenantId(tenantId)
                .epochSec(epochSec)
                .sourceTag(sourceTag)
                .valid(true)
                .fingerprint(fingerprint(username, tenantId, epochSec, sourceTag))
                .build());
    }

    private static String sanitizeField(String raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String trimmed = raw.trim()
                .replace("|", "_")
                .replace("\r", "")
                .replace("\n", "");
        return trimmed.isEmpty() ? fallback : trimmed;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WatermarkPayload {
        private String version;
        private String username;
        private String tenantId;
        private long epochSec;
        private String sourceTag;
        private boolean valid;
        private String fingerprint;
    }
}
