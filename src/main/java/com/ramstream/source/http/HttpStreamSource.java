package com.ramstream.source.http;

import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.AudioSourceData.RangeSlice;
import com.ramstream.source.shared.SeekableAudioSource;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Objects;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 无 Range 支持直链的降级顺序流音源，使用有界内存环形缓冲。
 *
 * <p>约束：仅允许读取当前窗口内的数据；若播放器请求已滑出窗口的历史偏移，直接抛出清晰异常而非无上限缓存。
 */
public final class HttpStreamSource implements SeekableAudioSource {

    public static final int DEFAULT_RING_BUFFER_BYTES = 4 * 1024 * 1024;
    private static final byte[] EMPTY = new byte[0];

    private final String sourceId;
    private final String displayName;
    private final String contentType;
    private final long knownLength;
    private final URI uri;
    private final OkHttpClient client;
    private final byte[] ringBuffer;

    private long writePos;
    private boolean eof;
    private boolean closed;
    private Call activeCall;
    private Response activeResponse;
    private InputStream activeStream;

    public HttpStreamSource(
            String sourceId,
            String displayName,
            String contentType,
            long knownLength,
            URI uri,
            OkHttpClient client,
            int ringBufferBytes) {
        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("sourceId must not be blank");
        }
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("displayName must not be blank");
        }
        if (ringBufferBytes <= 0) {
            throw new IllegalArgumentException("ringBufferBytes must be > 0, got " + ringBufferBytes);
        }
        this.sourceId = sourceId;
        this.displayName = displayName;
        this.contentType = contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType;
        this.knownLength = Math.max(0L, knownLength);
        this.uri = Objects.requireNonNull(uri, "uri must not be null");
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.ringBuffer = new byte[ringBufferBytes];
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
        return contentType;
    }

    @Override
    public long length() {
        return knownLength;
    }

    @Override
    public boolean supportsRange() {
        return false;
    }

    @Override
    public synchronized RangeSlice readRange(ByteRange range) throws IOException {
        Objects.requireNonNull(range, "range must not be null");
        if (closed) {
            throw new IOException("HttpStreamSource is closed: " + sourceId);
        }
        if (range.length() == 0) {
            return new RangeSlice(range.offset(), EMPTY);
        }
        ensureStreamOpen();

        long windowStart = Math.max(0L, writePos - ringBuffer.length);
        if (range.offset() < windowStart) {
            throw new IOException(
                    "Backward seek outside ring buffer window (requested=" + range.offset()
                            + ", windowStart=" + windowStart + ")");
        }

        long desiredEnd = range.offset() + range.length();
        while (!eof && writePos < desiredEnd) {
            int writeIndex = (int) (writePos % ringBuffer.length);
            int maxWrite = (int) Math.min(ringBuffer.length - writeIndex, desiredEnd - writePos);
            int n = activeStream.read(ringBuffer, writeIndex, maxWrite);
            if (n == -1) {
                eof = true;
                break;
            }
            writePos += n;
        }

        long currentWindowStart = Math.max(0L, writePos - ringBuffer.length);
        if (range.offset() < currentWindowStart) {
            throw new IOException("Requested offset evicted from ring buffer while advancing stream");
        }
        if (range.offset() >= writePos) {
            return new RangeSlice(range.offset(), EMPTY);
        }

        int available = (int) Math.min(range.length(), writePos - range.offset());
        byte[] result = new byte[available];
        long cursor = range.offset();
        int copied = 0;
        while (copied < available) {
            int readIndex = (int) (cursor % ringBuffer.length);
            int chunk = Math.min(available - copied, ringBuffer.length - readIndex);
            System.arraycopy(ringBuffer, readIndex, result, copied, chunk);
            cursor += chunk;
            copied += chunk;
        }
        return new RangeSlice(range.offset(), result);
    }

    private void ensureStreamOpen() throws IOException {
        if (activeStream != null) {
            return;
        }
        Request request = new Request.Builder().url(uri.toString()).get().build();
        Call call = client.newCall(request);
        activeCall = call;
        Response response = call.execute();
        if (!response.isSuccessful()) {
            response.close();
            throw new IOException("HTTP stream failed with status " + response.code());
        }
        ResponseBody body = response.body();
        if (body == null) {
            response.close();
            throw new IOException("HTTP stream returned empty body");
        }
        activeResponse = response;
        activeStream = body.byteStream();
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (activeCall != null) {
            activeCall.cancel();
            activeCall = null;
        }
        if (activeResponse != null) {
            activeResponse.close();
            activeResponse = null;
        }
        activeStream = null;
    }
}
