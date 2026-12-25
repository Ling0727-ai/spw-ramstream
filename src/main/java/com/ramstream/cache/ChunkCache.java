package com.ramstream.cache;

import com.ramstream.cache.CacheData.CacheStats;
import com.ramstream.cache.CacheData.ChunkKey;
import com.ramstream.cache.CacheData.ChunkLoader;
import java.io.IOException;

/**
 * 纯内存分块缓存契约。
 */
public interface ChunkCache {

    int chunkSizeBytes();

    long maxMemoryBytes();

    /**
     * 读取指定分块；未命中时调用 loader 并缓存。
     * 并发请求同一个 ChunkKey 时必须合并为单次底层加载（Singleflight）。
     */
    byte[] getOrLoad(ChunkKey key, ChunkLoader loader) throws IOException;

    /**
     * 仅从内存缓存查询（不触发加载）。
     */
    byte[] getIfPresent(ChunkKey key);

    /**
     * 淘汰指定音源的全部缓存分块。
     */
    void evictSource(String sourceId);

    /**
     * 清空全部缓存分块。
     */
    void clear();

    CacheStats stats();
}
