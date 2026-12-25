package com.ramstream.source.http;

import com.ramstream.source.http.HttpRangeSource.UrlRefresher;
import com.ramstream.source.shared.SeekableAudioSource;
import java.io.IOException;
import java.net.URI;
import java.util.Objects;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 探测远端 HTTP(S) 资源的 Range 支持与大小，自动创建 HttpRangeSource 或降级为 HttpStreamSource。
 */
public final class HttpSourceFactory {

    private HttpSourceFactory() {
    }

    public record ProbeResult(long contentLength, boolean supportsRange, String contentType) {
    }

    public static SeekableAudioSource open(
            String sourceId,
            String displayName,
            URI uri,
            OkHttpClient client,
            UrlRefresher urlRefresher)
            throws IOException {
        Objects.requireNonNull(uri, "uri must not be null");
        Objects.requireNonNull(client, "client must not be null");

        ProbeResult probe = probe(uri, client);
        if (probe.supportsRange() && probe.contentLength() >= 0) {
            return new HttpRangeSource(
                    sourceId, displayName, probe.contentType(), probe.contentLength(), uri, client, urlRefresher);
        }
        return new HttpStreamSource(
                sourceId,
                displayName,
                probe.contentType(),
                probe.contentLength(),
                uri,
                client,
                HttpStreamSource.DEFAULT_RING_BUFFER_BYTES);
    }

    static ProbeResult probe(URI uri, OkHttpClient client) throws IOException {
        Request headRequest = new Request.Builder().url(uri.toString()).head().build();
        try (Response headResponse = client.newCall(headRequest).execute()) {
            if (headResponse.isSuccessful()) {
                long length = parseContentLength(headResponse.header("Content-Length"));
                boolean acceptsRanges = "bytes".equalsIgnoreCase(headResponse.header("Accept-Ranges"));
                String contentType = headResponse.header("Content-Type");
                if (acceptsRanges && length >= 0) {
                    return new ProbeResult(length, true, contentType);
                }
            }
        }

        // HEAD 被拒绝或未显式声明 Accept-Ranges 时，用 1 字节 Range 探测回退
        Request rangeProbe = new Request.Builder()
                .url(uri.toString())
                .header("Range", "bytes=0-0")
                .get()
                .build();
        try (Response probeResponse = client.newCall(rangeProbe).execute()) {
            String contentType = probeResponse.header("Content-Type");
            if (probeResponse.code() == 206) {
                long total = parseTotalFromContentRange(probeResponse.header("Content-Range"));
                if (total >= 0) {
                    return new ProbeResult(total, true, contentType);
                }
            }
            if (probeResponse.isSuccessful()) {
                long length = parseContentLength(probeResponse.header("Content-Length"));
                return new ProbeResult(length, false, contentType);
            }
            throw new IOException("Failed to probe remote audio (HTTP " + probeResponse.code() + ")");
        }
    }

    private static long parseContentLength(String header) {
        if (header == null || header.isBlank()) {
            return -1L;
        }
        try {
            return Long.parseLong(header.trim());
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    private static long parseTotalFromContentRange(String header) {
        if (header == null || header.isBlank()) {
            return -1L;
        }
        int slash = header.lastIndexOf('/');
        if (slash < 0 || slash == header.length() - 1) {
            return -1L;
        }
        String totalPart = header.substring(slash + 1).trim();
        if ("*".equals(totalPart)) {
            return -1L;
        }
        try {
            return Long.parseLong(totalPart);
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }
}
