package com.ramstream.playback.preload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.ramstream.cache.CacheData.CacheConfig;
import com.ramstream.cache.CacheData.ChunkKey;
import com.ramstream.cache.LruChunkCache;
import com.ramstream.playback.preload.PreloadData.PreloadRequest;
import com.ramstream.playback.preload.PreloadData.PreloadStatus;
import com.ramstream.source.memory.InMemoryAudioSource;
import org.junit.jupiter.api.Test;

class PreloadServiceTest {

    @Test
    void prefetchesOnlyLeadingChunksIntoCache() throws Exception {
        byte[] data = new byte[64];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) i;
        }
        LruChunkCache cache = new LruChunkCache(new CacheConfig(16, 128));
        try (InMemoryAudioSource source = new InMemoryAudioSource("next-1", "next.flac", "audio/flac", data);
                PreloadService preload = new PreloadService(cache)) {

            preload.schedule(new PreloadRequest(source, 32));
            long deadline = System.currentTimeMillis() + 3000;
            while (preload.status() != PreloadStatus.COMPLETED && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(PreloadStatus.COMPLETED, preload.status());
            assertNotNull(cache.getIfPresent(new ChunkKey("next-1", 0)));
            assertNotNull(cache.getIfPresent(new ChunkKey("next-1", 1)));
            assertNull(cache.getIfPresent(new ChunkKey("next-1", 2)));
        }
    }
}
