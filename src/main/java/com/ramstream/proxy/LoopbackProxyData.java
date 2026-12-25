package com.ramstream.proxy;

import java.util.Objects;

/**
 * proxy 域共享数据模型。
 */
public final class LoopbackProxyData {

    private LoopbackProxyData() {
    }

    /**
     * 代理运行参数。
     *
     * @param readChunkSizeBytes 单次从音源切片并写入 Socket 的最大字节数
     */
    public record ProxyConfig(int readChunkSizeBytes) {
        public static final int DEFAULT_READ_CHUNK_SIZE_BYTES = 256 * 1024;

        public ProxyConfig {
            if (readChunkSizeBytes <= 0) {
                throw new IllegalArgumentException("readChunkSizeBytes must be > 0, got " + readChunkSizeBytes);
            }
        }

        public static ProxyConfig defaults() {
            return new ProxyConfig(DEFAULT_READ_CHUNK_SIZE_BYTES);
        }
    }

    /**
     * 闭区间 [startInclusive, endInclusive] 表示的 HTTP 字节范围。
     */
    public record HttpByteRange(long startInclusive, long endInclusive) {
        public HttpByteRange {
            if (startInclusive < 0) {
                throw new IllegalArgumentException("startInclusive must be >= 0, got " + startInclusive);
            }
            if (endInclusive < startInclusive) {
                throw new IllegalArgumentException(
                        "endInclusive (" + endInclusive + ") must be >= startInclusive (" + startInclusive + ")");
            }
        }

        public long contentLength() {
            return endInclusive - startInclusive + 1L;
        }
    }

    /**
     * Range 请求头解析结果（在 HTTP 边界收窄为强类型）。
     */
    public sealed interface RangeParseResult
            permits RangeParseResult.Full, RangeParseResult.Partial, RangeParseResult.Unsatisfiable, RangeParseResult.Invalid {

        record Full() implements RangeParseResult {
        }

        record Partial(HttpByteRange range) implements RangeParseResult {
            public Partial {
                Objects.requireNonNull(range, "range must not be null");
            }
        }

        record Unsatisfiable() implements RangeParseResult {
        }

        record Invalid(String reason) implements RangeParseResult {
        }
    }
}
