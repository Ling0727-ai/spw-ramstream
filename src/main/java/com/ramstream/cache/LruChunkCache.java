package com.ramstream.cache;

import com.ramstream.cache.CacheData.CacheConfig;
import com.ramstream.cache.CacheData.CacheStats;
import com.ramstream.cache.CacheData.ChunkKey;
import com.ramstream.cache.CacheData.ChunkLoader;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 基于访问序 LinkedHashMap 的定长分块纯内存 LRU 缓存，内置 Singleflight 并发请求合并。
 *
 * <p>锁边界：ReentrantLock 仅保护 LRU Map 的读写与淘汰，绝不持锁执行网络或磁盘 I/O。
 */
public final class LruChunkCache implements ChunkCache {

    private final CacheConfig config;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<ChunkKey, byte[]> entries;
    private final ConcurrentHashMap<ChunkKey, CompletableFuture<byte[]>> inFlight = new ConcurrentHashMap<>();

    private long currentBytes;
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong coalesced = new AtomicLong();
    private final AtomicLong evictions = new AtomicLong();

    public LruChunkCache(CacheConfig config) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.entries = new LinkedHashMap<>(64, 0.75f, true);
    }

    public LruChunkCache() {
        this(CacheConfig.defaults());
    }

    @Override
    public int chunkSizeBytes() {
        return config.chunkSizeBytes();
    }

    @Override
    public long maxMemoryBytes() {
        return config.maxMemoryBytes();
    }

    @Override
    public byte[] getIfPresent(ChunkKey key) {
        Objects.requireNonNull(key, "key must not be null");
        lock.lock();
        try {
            byte[] cached = entries.get(key);
            if (cached != null) {
                hits.incrementAndGet();
            }
            return cached;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public byte[] getOrLoad(ChunkKey key, ChunkLoader loader) throws IOException {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(loader, "loader must not be null");

        byte[] cached = getIfPresent(key);
        if (cached != null) {
            return cached;
        }

        CompletableFuture<byte[]> newFuture = new CompletableFuture<>();
        CompletableFuture<byte[]> existing = inFlight.putIfAbsent(key, newFuture);
        if (existing != null) {
            coalesced.incrementAndGet();
            return awaitFuture(existing);
        }

        misses.incrementAndGet();
        try {
            byte[] loaded = CacheData.requireNonNullChunk(loader.load(key));
            put(key, loaded);
            newFuture.complete(loaded);
            return loaded;
        } catch (Throwable ex) {
            newFuture.completeExceptionally(ex);
            if (ex instanceof IOException ioEx) {
                throw ioEx;
            }
            if (ex instanceof RuntimeException rtEx) {
                throw rtEx;
            }
            if (ex instanceof Error err) {
                throw err;
            }
            throw new IOException("Failed to load chunk " + key, ex);
        } finally {
            inFlight.remove(key, newFuture);
        }
    }

    @Override
    public void evictSource(String sourceId) {
        if (sourceId == null || sourceId.isBlank()) {
            return;
        }
        lock.lock();
        try {
            Iterator<Map.Entry<ChunkKey, byte[]>> iterator = entries.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<ChunkKey, byte[]> entry = iterator.next();
                if (sourceId.equals(entry.getKey().sourceId())) {
                    currentBytes -= entry.getValue().length;
                    iterator.remove();
                    evictions.incrementAndGet();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void clear() {
        lock.lock();
        try {
            entries.clear();
            currentBytes = 0L;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public CacheStats stats() {
        lock.lock();
        try {
            return new CacheStats(
                    hits.get(), misses.get(), coalesced.get(), evictions.get(), currentBytes, entries.size());
        } finally {
            lock.unlock();
        }
    }

    private void put(ChunkKey key, byte[] data) {
        if (data.length > config.maxMemoryBytes()) {
            // 单块超过总配额时不强行入缓存，避免把所有热块清空
            return;
        }
        lock.lock();
        try {
            byte[] previous = entries.put(key, data);
            if (previous != null) {
                currentBytes -= previous.length;
            }
            currentBytes += data.length;
            evictIfNeeded();
        } finally {
            lock.unlock();
        }
    }

    private void evictIfNeeded() {
        Iterator<Map.Entry<ChunkKey, byte[]>> iterator = entries.entrySet().iterator();
        while (currentBytes > config.maxMemoryBytes() && iterator.hasNext()) {
            Map.Entry<ChunkKey, byte[]> eldest = iterator.next();
            currentBytes -= eldest.getValue().length;
            iterator.remove();
            evictions.incrementAndGet();
        }
    }

    private static byte[] awaitFuture(CompletableFuture<byte[]> future) throws IOException {
        try {
            return future.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for coalesced chunk load", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof IOException ioEx) {
                throw ioEx;
            }
            if (cause instanceof RuntimeException rtEx) {
                throw rtEx;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new IOException("Coalesced chunk load failed", cause);
        }
    }
}
