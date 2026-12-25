package com.ramstream.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ramstream.cache.CacheData.CacheConfig;
import com.ramstream.cache.CacheData.CacheStats;
import com.ramstream.cache.CacheData.ChunkKey;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LruChunkCacheTest {

    @Test
    void evictsLeastRecentlyUsedEntriesWithinBudget() throws Exception {
        // 每块 4 字节，上限 8 字节（最多保留 2 块）
        LruChunkCache cache = new LruChunkCache(new CacheConfig(4, 8));
        ChunkKey k0 = new ChunkKey("s1", 0);
        ChunkKey k1 = new ChunkKey("s1", 1);
        ChunkKey k2 = new ChunkKey("s1", 2);

        cache.getOrLoad(k0, k -> new byte[] {0, 0, 0, 0});
        cache.getOrLoad(k1, k -> new byte[] {1, 1, 1, 1});
        // 访问 k0，使其成为最近使用；k1 变成最久未使用
        assertNotNull(cache.getIfPresent(k0));

        cache.getOrLoad(k2, k -> new byte[] {2, 2, 2, 2});

        assertNotNull(cache.getIfPresent(k0));
        assertNull(cache.getIfPresent(k1));
        assertNotNull(cache.getIfPresent(k2));

        CacheStats stats = cache.stats();
        assertEquals(8, stats.currentBytes());
        assertEquals(2, stats.entryCount());
        assertEquals(1, stats.evictions());
    }

    @Test
    void coalescesConcurrentLoadsForSameChunkKey() throws Exception {
        LruChunkCache cache = new LruChunkCache(new CacheConfig(16, 64));
        ChunkKey key = new ChunkKey("track-a", 3);
        AtomicInteger loadCount = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch loaderEntered = new CountDownLatch(1);
        byte[] expected = new byte[] {7, 8, 9, 10};

        int threads = 8;
        List<Future<byte[]>> futures = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await();
                    return cache.getOrLoad(key, k -> {
                        loadCount.incrementAndGet();
                        loaderEntered.countDown();
                        Thread.sleep(80);
                        return expected;
                    });
                }));
            }
            startGate.countDown();
            assertTrue(loaderEntered.await(5, TimeUnit.SECONDS));
            for (Future<byte[]> future : futures) {
                assertArrayEquals(expected, future.get(5, TimeUnit.SECONDS));
            }
        }

        assertEquals(1, loadCount.get());
        CacheStats stats = cache.stats();
        assertEquals(1, stats.misses());
        assertEquals(threads - 1, stats.coalesced());
    }

    @Test
    void doesNotCacheFailedLoadAndAllowsRetry() throws Exception {
        LruChunkCache cache = new LruChunkCache(new CacheConfig(8, 32));
        ChunkKey key = new ChunkKey("track-b", 0);
        AtomicInteger attempts = new AtomicInteger();

        assertThrows(IOException.class, () -> cache.getOrLoad(key, k -> {
            attempts.incrementAndGet();
            throw new IOException("transient failure");
        }));
        assertNull(cache.getIfPresent(key));

        byte[] recovered = cache.getOrLoad(key, k -> {
            attempts.incrementAndGet();
            return new byte[] {1, 2, 3, 4};
        });
        assertArrayEquals(new byte[] {1, 2, 3, 4}, recovered);
        assertEquals(2, attempts.get());
    }

    @Test
    void evictSourceRemovesOnlyMatchingSource() throws Exception {
        LruChunkCache cache = new LruChunkCache(new CacheConfig(4, 32));
        cache.getOrLoad(new ChunkKey("s1", 0), k -> new byte[] {1, 2, 3, 4});
        cache.getOrLoad(new ChunkKey("s2", 0), k -> new byte[] {5, 6, 7, 8});

        cache.evictSource("s1");

        assertNull(cache.getIfPresent(new ChunkKey("s1", 0)));
        assertNotNull(cache.getIfPresent(new ChunkKey("s2", 0)));
    }
}
