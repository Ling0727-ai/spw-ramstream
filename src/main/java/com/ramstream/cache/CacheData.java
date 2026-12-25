package com.ramstream.cache;

import java.util.Objects;

/**
 * cache 域共享值对象与配置。
 */
public final class CacheData {

    private CacheData() {
    }

    /**
     * 内存分块缓存配置。
     *
     * @param chunkSizeBytes 单个固定分块字节数
     * @param maxMemoryBytes 缓存总字节数上限（不含 JVM 对象头开销）
     */
    public record CacheConfig(int chunkSizeBytes, long maxMemoryBytes) {
        public static final int DEFAULT_CHUNK_SIZE_BYTES = 512 * 1024;
        public static final long DEFAULT_MAX_MEMORY_BYTES = 128L * 1024 * 1024;

        public CacheConfig {
            if (chunkSizeBytes <= 0) {
                throw new IllegalArgumentException("chunkSizeBytes must be > 0, got " + chunkSizeBytes);
            }
            if (maxMemoryBytes < chunkSizeBytes) {
                throw new IllegalArgumentException(
                        "maxMemoryBytes (" + maxMemoryBytes + ") must be >= chunkSizeBytes (" + chunkSizeBytes + ")");
            }
        }

        public static CacheConfig defaults() {
            return new CacheConfig(DEFAULT_CHUNK_SIZE_BYTES, DEFAULT_MAX_MEMORY_BYTES);
        }
    }

    /**
     * 唯一标识一个曲目内的某个定长分块。
     */
    public record ChunkKey(String sourceId, long chunkIndex) {
        public ChunkKey {
            if (sourceId == null || sourceId.isBlank()) {
                throw new IllegalArgumentException("sourceId must not be blank");
            }
            if (chunkIndex < 0) {
                throw new IllegalArgumentException("chunkIndex must be >= 0, got " + chunkIndex);
            }
        }
    }

    /**
     * 缓存运行统计快照。
     */
    public record CacheStats(
            long hits, long misses, long coalesced, long evictions, long currentBytes, int entryCount) {
        public CacheStats {
            if (hits < 0 || misses < 0 || coalesced < 0 || evictions < 0 || currentBytes < 0 || entryCount < 0) {
                throw new IllegalArgumentException("CacheStats counters must be >= 0");
            }
        }
    }

    /**
     * 分块未命中时的底层加载回调。
     */
    @FunctionalInterface
    public interface ChunkLoader {
        byte[] load(ChunkKey key) throws Exception;
    }

    static byte[] requireNonNullChunk(byte[] loaded) {
        return Objects.requireNonNull(loaded, "ChunkLoader returned null");
    }
}
