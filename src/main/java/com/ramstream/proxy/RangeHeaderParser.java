package com.ramstream.proxy;

import com.ramstream.proxy.LoopbackProxyData.HttpByteRange;
import com.ramstream.proxy.LoopbackProxyData.RangeParseResult;

/**
 * RFC 9110 单段 bytes Range 头解析器。
 * 遇到多段 Range 时返回 Full（按规范允许服务端忽略并返回 200 全量）。
 */
public final class RangeHeaderParser {

    private static final String BYTES_PREFIX = "bytes=";

    private RangeHeaderParser() {
    }

    public static RangeParseResult parse(String headerValue, long totalLength) {
        if (totalLength < 0) {
            throw new IllegalArgumentException("totalLength must be >= 0, got " + totalLength);
        }
        if (headerValue == null || headerValue.isBlank()) {
            return new RangeParseResult.Full();
        }
        String trimmed = headerValue.trim();
        if (!trimmed.regionMatches(true, 0, BYTES_PREFIX, 0, BYTES_PREFIX.length())) {
            return new RangeParseResult.Invalid("Unsupported range unit");
        }
        String spec = trimmed.substring(BYTES_PREFIX.length()).trim();
        if (spec.isEmpty()) {
            return new RangeParseResult.Invalid("Empty range specification");
        }
        if (spec.indexOf(',') >= 0) {
            // 暂不支持 multipart/byteranges，按 RFC 9110 回退全量 200
            return new RangeParseResult.Full();
        }
        int dashIndex = spec.indexOf('-');
        if (dashIndex < 0 || spec.indexOf('-', dashIndex + 1) >= 0) {
            return new RangeParseResult.Invalid("Malformed range syntax");
        }
        if (totalLength == 0) {
            return new RangeParseResult.Unsatisfiable();
        }

        String startPart = spec.substring(0, dashIndex).trim();
        String endPart = spec.substring(dashIndex + 1).trim();

        if (startPart.isEmpty() && endPart.isEmpty()) {
            return new RangeParseResult.Invalid("Both range bounds are empty");
        }

        if (startPart.isEmpty()) {
            return parseSuffixRange(endPart, totalLength);
        }
        return parseStandardRange(startPart, endPart, totalLength);
    }

    private static RangeParseResult parseSuffixRange(String suffixPart, long totalLength) {
        long suffixLength = parseNonNegativeLong(suffixPart);
        if (suffixLength < 0) {
            return new RangeParseResult.Invalid("Invalid suffix length");
        }
        if (suffixLength == 0) {
            return new RangeParseResult.Unsatisfiable();
        }
        long start = suffixLength >= totalLength ? 0L : totalLength - suffixLength;
        return new RangeParseResult.Partial(new HttpByteRange(start, totalLength - 1L));
    }

    private static RangeParseResult parseStandardRange(String startPart, String endPart, long totalLength) {
        long start = parseNonNegativeLong(startPart);
        if (start < 0) {
            return new RangeParseResult.Invalid("Invalid start offset");
        }
        if (start >= totalLength) {
            return new RangeParseResult.Unsatisfiable();
        }

        long end;
        if (endPart.isEmpty()) {
            end = totalLength - 1L;
        } else {
            end = parseNonNegativeLong(endPart);
            if (end < 0) {
                return new RangeParseResult.Invalid("Invalid end offset");
            }
            if (end < start) {
                return new RangeParseResult.Invalid("End offset precedes start offset");
            }
            end = Math.min(end, totalLength - 1L);
        }
        return new RangeParseResult.Partial(new HttpByteRange(start, end));
    }

    private static long parseNonNegativeLong(String digits) {
        if (digits.isEmpty()) {
            return -1L;
        }
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') {
                return -1L;
            }
        }
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }
}
