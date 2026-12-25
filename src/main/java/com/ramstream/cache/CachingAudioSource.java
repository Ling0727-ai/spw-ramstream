package com.ramstream.cache;

import com.ramstream.cache.CacheData.ChunkKey;
import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.AudioSourceData.RangeSlice;
import com.ramstream.source.shared.SeekableAudioSource;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 分块缓存装饰器：将任意随机读取请求切分为定长 Chunk，经 ChunkCache 复用与合并。
 * 内置异步顺序预读（Read-ahead），避免远端高 RTT（如网盘 WebDAV）导致播放卡顿。
 */
public final class CachingAudioSource implements SeekableAudioSource {

    private static final byte[] EMPTY = new byte[0];
    private static final int DEFAULT_READ_AHEAD_CHUNKS = 2;

    private static final ExecutorService READ_AHEAD_EXECUTOR = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "spw-ramstream-readahead");
        thread.setDaemon(true);
        return thread;
    });

    private final SeekableAudioSource delegate;
    private final ChunkCache cache;
    private final boolean evictOnClose;
    private final int readAheadChunks;
    private volatile boolean closed;

    public CachingAudioSource(
            SeekableAudioSource delegate, ChunkCache cache, boolean evictOnClose, int readAheadChunks) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.cache = Objects.requireNonNull(cache, "cache must not be null");
        this.evictOnClose = evictOnClose;
        this.readAheadChunks = Math.max(0, readAheadChunks);
    }

    public CachingAudioSource(SeekableAudioSource delegate, ChunkCache cache, boolean evictOnClose) {
        this(delegate, cache, evictOnClose, DEFAULT_READ_AHEAD_CHUNKS);
    }

    public CachingAudioSource(SeekableAudioSource delegate, ChunkCache cache) {
        this(delegate, cache, false, DEFAULT_READ_AHEAD_CHUNKS);
    }

    @Override
    public String sourceId() {
        return delegate.sourceId();
    }

    @Override
    public String displayName() {
        return delegate.displayName();
    }

    @Override
    public String contentType() {
        return delegate.contentType();
    }

    @Override
    public long length() {
        return delegate.length();
    }

    @Override
    public boolean supportsRange() {
        return delegate.supportsRange();
    }

    @Override
    public RangeSlice readRange(ByteRange range) throws IOException {
        Objects.requireNonNull(range, "range must not be null");
        if (!delegate.supportsRange()) {
            return delegate.readRange(range);
        }

        long totalLength = delegate.length();
        if (range.offset() >= totalLength || range.length() == 0) {
            return new RangeSlice(range.offset(), EMPTY);
        }

        long available = totalLength - range.offset();
        int targetLength = (int) Math.min(available, range.length());
        int chunkSize = cache.chunkSizeBytes();
        byte[] output = new byte[targetLength];

        long cursor = range.offset();
        long lastChunkIndex = -1L;
        int written = 0;
        while (written < targetLength) {
            long chunkIndex = cursor / chunkSize;
            int offsetInChunk = (int) (cursor % chunkSize);
            ChunkKey key = new ChunkKey(delegate.sourceId(), chunkIndex);

            byte[] chunkData = cache.getOrLoad(key, k -> loadFullChunk(k.chunkIndex(), chunkSize, totalLength));
            lastChunkIndex = chunkIndex;
            if (offsetInChunk >= chunkData.length) {
                break;
            }
            int copyLength = Math.min(targetLength - written, chunkData.length - offsetInChunk);
            System.arraycopy(chunkData, offsetInChunk, output, written, copyLength);
            cursor += copyLength;
            written += copyLength;
        }

        if (lastChunkIndex >= 0 && readAheadChunks > 0 && !closed) {
            scheduleReadAhead(lastChunkIndex + 1L, chunkSize, totalLength);
        }

        if (written == targetLength) {
            return new RangeSlice(range.offset(), output);
        }
        byte[] trimmed = new byte[written];
        System.arraycopy(output, 0, trimmed, 0, written);
        return new RangeSlice(range.offset(), trimmed);
    }

    private void scheduleReadAhead(long startChunkIndex, int chunkSize, long totalLength) {
        long maxChunks = (totalLength + chunkSize - 1L) / chunkSize;
        for (int i = 0; i < readAheadChunks; i++) {
            long targetIndex = startChunkIndex + i;
            if (targetIndex >= maxChunks) {
                break;
            }
            ChunkKey aheadKey = new ChunkKey(delegate.sourceId(), targetIndex);
            if (cache.getIfPresent(aheadKey) != null) {
                continue;
            }
            READ_AHEAD_EXECUTOR.submit(() -> {
                if (closed) {
                    return;
                }
                try {
                    cache.getOrLoad(aheadKey, k -> loadFullChunk(k.chunkIndex(), chunkSize, totalLength));
                } catch (IOException | RuntimeException ignored) {
                    // 预读失败不影响当前播放
                }
            });
        }
    }

    private byte[] loadFullChunk(long chunkIndex, int chunkSize, long totalLength) throws IOException {
        long chunkStart = chunkIndex * chunkSize;
        if (chunkStart >= totalLength) {
            return EMPTY;
        }
        int expectedLength = (int) Math.min(chunkSize, totalLength - chunkStart);
        RangeSlice slice = delegate.readRange(new ByteRange(chunkStart, expectedLength));
        return slice.data();
    }

    @Override
    public void close() throws IOException {
        closed = true;
        try {
            if (evictOnClose) {
                cache.evictSource(delegate.sourceId());
            }
        } finally {
            delegate.close();
        }
    }
}
