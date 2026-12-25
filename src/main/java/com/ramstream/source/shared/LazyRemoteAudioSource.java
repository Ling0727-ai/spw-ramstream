package com.ramstream.source.shared;

import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.AudioSourceData.RangeSlice;
import java.io.IOException;
import java.util.Objects;

/**
 * 真正按需打开的懒加载远程音源代理。
 *
 * <p>入队时不发起任何 HEAD/Range/SMB 打开请求；直接复用目录列表已知的 contentLength 与 contentType，
 * 直到播放器首次调用 readRange() 时才真正打开底层远程连接。
 */
public final class LazyRemoteAudioSource implements SeekableAudioSource {

    @FunctionalInterface
    public interface SourceOpener {
        SeekableAudioSource open() throws IOException;
    }

    private final String sourceId;
    private final String displayName;
    private final String contentType;
    private final long knownLength;
    private final SourceOpener opener;
    private volatile SeekableAudioSource delegate;
    private volatile boolean closed;

    public LazyRemoteAudioSource(
            String sourceId,
            String displayName,
            String contentType,
            long knownLength,
            SourceOpener opener) {
        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("sourceId must not be blank");
        }
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("displayName must not be blank");
        }
        this.sourceId = sourceId;
        this.displayName = displayName;
        this.contentType = contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType;
        this.knownLength = Math.max(0L, knownLength);
        this.opener = Objects.requireNonNull(opener, "opener must not be null");
    }

    @Override
    public String sourceId() {
        return sourceId;
    }

    @Override
    public String displayName() {
        return displayName;
    }

    @Override
    public String contentType() {
        SeekableAudioSource current = delegate;
        return current != null ? current.contentType() : contentType;
    }

    @Override
    public long length() {
        SeekableAudioSource current = delegate;
        return current != null ? current.length() : knownLength;
    }

    @Override
    public boolean supportsRange() {
        SeekableAudioSource current = delegate;
        return current == null || current.supportsRange();
    }

    @Override
    public RangeSlice readRange(ByteRange range) throws IOException {
        return ensureOpened().readRange(range);
    }

    private SeekableAudioSource ensureOpened() throws IOException {
        SeekableAudioSource current = delegate;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (closed) {
                throw new IOException("LazyRemoteAudioSource is closed: " + sourceId);
            }
            if (delegate == null) {
                delegate = Objects.requireNonNull(opener.open(), "SourceOpener returned null");
            }
            return delegate;
        }
    }

    @Override
    public void close() throws IOException {
        SeekableAudioSource toClose;
        synchronized (this) {
            closed = true;
            toClose = delegate;
            delegate = null;
        }
        if (toClose != null) {
            toClose.close();
        }
    }
}
