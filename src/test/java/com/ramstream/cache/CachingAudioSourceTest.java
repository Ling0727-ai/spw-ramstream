package com.ramstream.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ramstream.cache.CacheData.CacheConfig;
import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.AudioSourceData.RangeSlice;
import com.ramstream.source.shared.SeekableAudioSource;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CachingAudioSourceTest {

    @Test
    void slicesAcrossChunksAndReusesCachedBlocks() throws Exception {
        byte[] payload = new byte[20];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i + 1);
        }

        AtomicInteger backendCalls = new AtomicInteger();
        SeekableAudioSource backend = new SeekableAudioSource() {
            @Override
            public String sourceId() {
                return "cached-track";
            }

            @Override
            public String displayName() {
                return "cached.flac";
            }

            @Override
            public String contentType() {
                return "audio/flac";
            }

            @Override
            public long length() {
                return payload.length;
            }

            @Override
            public boolean supportsRange() {
                return true;
            }

            @Override
            public RangeSlice readRange(ByteRange range) {
                backendCalls.incrementAndGet();
                int start = (int) range.offset();
                int end = Math.min(payload.length, start + range.length());
                return new RangeSlice(range.offset(), Arrays.copyOfRange(payload, start, end));
            }

            @Override
            public void close() {
            }
        };

        LruChunkCache cache = new LruChunkCache(new CacheConfig(8, 64));
        try (CachingAudioSource cached = new CachingAudioSource(backend, cache, true, 0)) {
            // 跨第 0 块（0..7）和第 1 块（8..15）
            RangeSlice first = cached.readRange(new ByteRange(4, 8));
            assertArrayEquals(Arrays.copyOfRange(payload, 4, 12), first.data());
            assertEquals(2, backendCalls.get());

            // 再次读取同一范围，完全命中缓存不回源
            RangeSlice second = cached.readRange(new ByteRange(5, 6));
            assertArrayEquals(Arrays.copyOfRange(payload, 5, 11), second.data());
            assertEquals(2, backendCalls.get());
        }
        assertEquals(0, cache.stats().entryCount());
    }
}
