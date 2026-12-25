package com.ramstream.playback.preload;

import com.ramstream.cache.CacheData.ChunkKey;
import com.ramstream.cache.ChunkCache;
import com.ramstream.playback.preload.PreloadData.PreloadRequest;
import com.ramstream.playback.preload.PreloadData.PreloadStatus;
import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.SeekableAudioSource;
import java.io.Closeable;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单线程低优先级异步预取服务：
 * 在当前曲目播放时预取下一首的开头分块（默认 1 MB）进内存缓存；
 * 新预取任务到达或用户快速切歌时立即取消上一个任务，避免浪费带宽与连接池。
 */
public final class PreloadService implements Closeable {

    private final ChunkCache cache;
    private final ExecutorService executor;
    private final AtomicReference<PreloadStatus> status = new AtomicReference<>(PreloadStatus.IDLE);
    private Future<?> activeTask;
    private volatile boolean closed;

    public PreloadService(ChunkCache cache) {
        this.cache = Objects.requireNonNull(cache, "cache must not be null");
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "spw-ramstream-preload");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY + 1);
            return thread;
        });
    }

    public synchronized void schedule(PreloadRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        if (closed || !request.source().supportsRange()) {
            return;
        }
        cancelActive();
        status.set(PreloadStatus.RUNNING);
        activeTask = executor.submit(() -> runPrefetch(request));
    }

    public synchronized void cancelActive() {
        Future<?> current = activeTask;
        if (current != null && !current.isDone()) {
            current.cancel(true);
            status.set(PreloadStatus.CANCELLED);
        }
        activeTask = null;
    }

    public PreloadStatus status() {
        return status.get();
    }

    private void runPrefetch(PreloadRequest request) {
        SeekableAudioSource source = request.source();
        long totalLength = source.length();
        long bytesToPrefetch = Math.min(totalLength, request.prefetchBytes());
        int chunkSize = cache.chunkSizeBytes();
        long chunkCount = (bytesToPrefetch + chunkSize - 1L) / chunkSize;

        try {
            for (long i = 0; i < chunkCount; i++) {
                if (closed || Thread.currentThread().isInterrupted()) {
                    status.set(PreloadStatus.CANCELLED);
                    return;
                }
                final long chunkIndex = i;
                long offset = chunkIndex * chunkSize;
                int length = (int) Math.min(chunkSize, totalLength - offset);
                ChunkKey key = new ChunkKey(source.sourceId(), chunkIndex);
                cache.getOrLoad(key, k -> source.readRange(new ByteRange(offset, length)).data());
            }
            status.set(PreloadStatus.COMPLETED);
        } catch (Exception ex) {
            if (Thread.currentThread().isInterrupted() || closed) {
                status.set(PreloadStatus.CANCELLED);
            } else {
                status.set(PreloadStatus.FAILED);
            }
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        cancelActive();
        executor.shutdownNow();
    }
}
