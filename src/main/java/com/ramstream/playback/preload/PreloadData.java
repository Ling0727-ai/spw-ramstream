package com.ramstream.playback.preload;

import com.ramstream.source.shared.SeekableAudioSource;
import java.util.Objects;

/**
 * 下一首首块异步预取数据模型。
 */
public final class PreloadData {

    private PreloadData() {
    }

    public static final int DEFAULT_PREFETCH_BYTES = 1024 * 1024;

    public enum PreloadStatus {
        IDLE,
        RUNNING,
        COMPLETED,
        CANCELLED,
        FAILED
    }

    public record PreloadRequest(SeekableAudioSource source, int prefetchBytes) {
        public PreloadRequest {
            Objects.requireNonNull(source, "source must not be null");
            if (prefetchBytes <= 0) {
                throw new IllegalArgumentException("prefetchBytes must be > 0, got " + prefetchBytes);
            }
        }

        public static PreloadRequest of(SeekableAudioSource source) {
            return new PreloadRequest(source, DEFAULT_PREFETCH_BYTES);
        }
    }
}
