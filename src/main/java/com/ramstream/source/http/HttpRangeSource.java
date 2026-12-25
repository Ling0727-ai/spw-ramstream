package com.ramstream.source.http;

import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.AudioSourceData.RangeSlice;
import com.ramstream.source.shared.SeekableAudioSource;
import java.io.IOException;
import java.net.URI;
import java.util.Objects;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 支持 HTTP Range (206 Partial Content) 的远程随机读取音源。
 * 支持在遇到 401/403/410 时通过 UrlRefresher 触发单次临时直链刷新重试。
 */
public final class HttpRangeSource implements SeekableAudioSource {

    private static final byte[] EMPTY = new byte[0];

    @FunctionalInterface
    public interface UrlRefresher {
        URI refresh(URI expiredUri) throws IOException;
    }

    private final String sourceId;
    private final String displayName;
    private final String contentType;
    private final long totalLength;
    private final OkHttpClient client;
    private final UrlRefresher urlRefresher;
    private volatile URI currentUri;
    private volatile Call activeCall;
    private volatile boolean closed;

    public HttpRangeSource(
            String sourceId,
            String displayName,
            String contentType,
            long totalLength,
            URI uri,
            OkHttpClient client,
            UrlRefresher urlRefresher) {
        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("sourceId must not be blank");
        }
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("displayName must not be blank");
        }
        if (totalLength < 0) {
            throw new IllegalArgumentException("totalLength must be >= 0, got " + totalLength);
        }
        this.sourceId = sourceId;
        this.displayName = displayName;
        this.contentType = contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType;
        this.totalLength = totalLength;
        this.currentUri = Objects.requireNonNull(uri, "uri must not be null");
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.urlRefresher = urlRefresher;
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
        return totalLength;
    }

    @Override
    public boolean supportsRange() {
        return true;
    }

    @Override
    public RangeSlice readRange(ByteRange range) throws IOException {
        Objects.requireNonNull(range, "range must not be null");
        ensureOpen();
        if (range.offset() >= totalLength || range.length() == 0) {
            return new RangeSlice(range.offset(), EMPTY);
        }
        long endInclusive = Math.min(totalLength - 1L, range.offset() + range.length() - 1L);
        return executeRangeRequest(range.offset(), endInclusive, true);
    }

    private RangeSlice executeRangeRequest(long startInclusive, long endInclusive, boolean allowRefresh)
            throws IOException {
        String rangeHeader = "bytes=" + startInclusive + "-" + endInclusive;
        Request request = new Request.Builder()
                .url(currentUri.toString())
                .header("Range", rangeHeader)
                .get()
                .build();

        Call call = client.newCall(request);
        activeCall = call;
        try (Response response = call.execute()) {
            int code = response.code();
            if (allowRefresh && urlRefresher != null && (code == 401 || code == 403 || code == 410)) {
                URI refreshed = urlRefresher.refresh(currentUri);
                if (refreshed != null) {
                    currentUri = refreshed;
                    return executeRangeRequest(startInclusive, endInclusive, false);
                }
            }
            if (code == 206) {
                ResponseBody body = response.body();
                if (body == null) {
                    throw new IOException("Empty body on 206 response for " + sourceId);
                }
                return new RangeSlice(startInclusive, body.bytes());
            }
            if (code == 200 && startInclusive == 0L) {
                ResponseBody body = response.body();
                if (body == null) {
                    throw new IOException("Empty body on 200 response for " + sourceId);
                }
                int expected = (int) (endInclusive - startInclusive + 1L);
                byte[] buffer = new byte[expected];
                int read = readFully(body.byteStream(), buffer);
                if (read == expected) {
                    return new RangeSlice(0L, buffer);
                }
                byte[] trimmed = new byte[read];
                System.arraycopy(buffer, 0, trimmed, 0, read);
                return new RangeSlice(0L, trimmed);
            }
            throw new IOException("Unexpected HTTP status " + code + " for range " + rangeHeader);
        } finally {
            if (activeCall == call) {
                activeCall = null;
            }
        }
    }

    private static int readFully(java.io.InputStream in, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int n = in.read(buffer, offset, buffer.length - offset);
            if (n == -1) {
                break;
            }
            offset += n;
        }
        return offset;
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("HttpRangeSource is closed: " + sourceId);
        }
    }

    @Override
    public void close() {
        closed = true;
        Call call = activeCall;
        if (call != null) {
            call.cancel();
            activeCall = null;
        }
    }
}
