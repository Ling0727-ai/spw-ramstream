package com.ramstream.source.shared;

import java.util.Objects;

/**
 * source 域共享的值对象与边界校验。
 */
public final class AudioSourceData {

    private AudioSourceData() {
    }

    /**
     * 表示 [offset, offset + length) 的字节读取区间。
     */
    public record ByteRange(long offset, int length) {
        public ByteRange {
            if (offset < 0) {
                throw new IllegalArgumentException("offset must be >= 0, got " + offset);
            }
            if (length < 0) {
                throw new IllegalArgumentException("length must be >= 0, got " + length);
            }
        }
    }

    /**
     * 一次区间读取的结果切片。
     */
    public record RangeSlice(long offset, byte[] data) {
        public RangeSlice {
            if (offset < 0) {
                throw new IllegalArgumentException("offset must be >= 0, got " + offset);
            }
            Objects.requireNonNull(data, "data must not be null");
        }

        public int length() {
            return data.length;
        }
    }
}
