package com.ramstream.proxy;

import com.ramstream.proxy.LoopbackProxyData.HttpByteRange;
import com.ramstream.proxy.LoopbackProxyData.ProxyConfig;
import com.ramstream.proxy.LoopbackProxyData.RangeParseResult;
import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.AudioSourceData.RangeSlice;
import com.ramstream.source.shared.SeekableAudioSource;
import com.ramstream.webui.ManagementHandler;
import com.ramstream.webui.ManagementHandler.HttpReply;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 仅绑定 127.0.0.1 随机端口的回环 HTTP/1.1 Range 代理服务。
 *
 * <p>仅依赖 java.base 中的 ServerSocket（不依赖 jdk.httpserver 模块），确保兼容 SPW 精简版 jlink 运行时。
 * 安全边界：严禁绑定 0.0.0.0；所有请求必须校验随机 128-bit Path Token；不返回 CORS 通配头。
 */
public final class LoopbackProxyServer implements Closeable {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final int MAX_HEADER_LINE_LENGTH = 8 * 1024;
    private static final int MAX_HEADER_COUNT = 64;
    private static final int MAX_BODY_BYTES = 1024 * 1024;

    private final ProxyConfig config;
    private final byte[] pathTokenBytes;
    private final ConcurrentHashMap<String, SeekableAudioSource> registeredSources = new ConcurrentHashMap<>();
    private final ServerSocket serverSocket;
    private final ExecutorService executor;
    private volatile ManagementHandler managementHandler;
    private volatile boolean closed;

    public LoopbackProxyServer(ProxyConfig config) throws IOException {
        this.config = Objects.requireNonNull(config, "config must not be null");
        String token = generateToken();
        this.pathTokenBytes = token.getBytes(StandardCharsets.US_ASCII);

        this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.executor.submit(this::acceptLoop);
    }

    public LoopbackProxyServer() throws IOException {
        this(ProxyConfig.defaults());
    }

    public int port() {
        return serverSocket.getLocalPort();
    }

    public void setManagementHandler(ManagementHandler managementHandler) {
        this.managementHandler = managementHandler;
    }

    public String managementUiUrl() {
        ensureOpen();
        String token = new String(pathTokenBytes, StandardCharsets.US_ASCII);
        return "http://127.0.0.1:" + port() + "/" + token + "/ui";
    }

    /**
     * 注册音源并返回仅本机可访问的回环 URL（含随机 Path Token）。
     * 调用方请勿将返回值原文写入日志；如需记录请先经过 SensitiveRedactor.redact(...)。
     */
    public String registerSource(SeekableAudioSource source) {
        Objects.requireNonNull(source, "source must not be null");
        ensureOpen();
        registeredSources.put(source.sourceId(), source);
        String encodedId = URLEncoder.encode(source.sourceId(), StandardCharsets.UTF_8);
        String encodedName = URLEncoder.encode(source.displayName(), StandardCharsets.UTF_8);
        String token = new String(pathTokenBytes, StandardCharsets.US_ASCII);
        return "http://127.0.0.1:" + port() + "/" + token + "/" + encodedId + "/" + encodedName;
    }

    public void unregisterSource(String sourceId) {
        if (sourceId != null) {
            registeredSources.remove(sourceId);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        registeredSources.clear();
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // 关闭时忽略底层 Socket 已关闭异常
        }
        executor.shutdownNow();
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket socket = serverSocket.accept();
                if (closed) {
                    socket.close();
                    return;
                }
                executor.submit(() -> handleConnection(socket));
            } catch (IOException ex) {
                if (closed) {
                    return;
                }
            }
        }
    }

    private void handleConnection(Socket socket) {
        try (Socket conn = socket) {
            conn.setTcpNoDelay(true);
            conn.setSoTimeout(30_000);
            InputStream in = new BufferedInputStream(conn.getInputStream());
            OutputStream out = new BufferedOutputStream(conn.getOutputStream());

            String requestLine = readLineAscii(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeStatusOnly(out, 400, "Bad Request", Map.of());
                return;
            }

            String method = parts[0];
            String rawTarget = parts[1];
            Map<String, String> requestHeaders = readHeaders(in);
            if (requestHeaders == null) {
                writeStatusOnly(out, 431, "Request Header Fields Too Large", Map.of());
                return;
            }

            String rawPath = stripQueryAndFragment(rawTarget);
            String rawQuery = extractQuery(rawTarget);
            String[] segments = splitPathSegments(rawPath);
            if (segments.length < 2 || !constantTimeTokenEquals(segments[0])) {
                writeStatusOnly(out, 404, "Not Found", Map.of());
                return;
            }

            ManagementHandler handler = managementHandler;
            if (handler != null && handler.canHandle(segments)) {
                byte[] requestBody = readRequestBody(in, requestHeaders.get("content-length"));
                if (requestBody == null) {
                    writeStatusOnly(out, 413, "Payload Too Large", Map.of());
                    return;
                }
                HttpReply reply = handler.handle(method, segments, rawQuery, requestBody);
                writeReply(out, reply, "HEAD".equalsIgnoreCase(method));
                return;
            }

            boolean isHead = "HEAD".equalsIgnoreCase(method);
            boolean isGet = "GET".equalsIgnoreCase(method);
            if (!isHead && !isGet) {
                writeStatusOnly(out, 405, "Method Not Allowed", Map.of("Allow", "GET, HEAD"));
                return;
            }

            String sourceId = URLDecoder.decode(segments[1], StandardCharsets.UTF_8);
            SeekableAudioSource source = registeredSources.get(sourceId);
            if (source == null) {
                writeStatusOnly(out, 404, "Not Found", Map.of());
                return;
            }

            serveSource(out, source, requestHeaders.get("range"), isHead);
        } catch (IOException ignored) {
            // 客户端切歌或主动断开连接时静默中止本次响应
        }
    }

    private void serveSource(OutputStream out, SeekableAudioSource source, String rangeHeader, boolean isHead)
            throws IOException {
        long totalLength = source.length();
        String acceptRanges = source.supportsRange() ? "bytes" : "none";

        if (!source.supportsRange() || rangeHeader == null || rangeHeader.isBlank()) {
            sendFull(out, source, totalLength, acceptRanges, isHead);
            return;
        }

        RangeParseResult parseResult = RangeHeaderParser.parse(rangeHeader, totalLength);
        switch (parseResult) {
            case RangeParseResult.Full() -> sendFull(out, source, totalLength, acceptRanges, isHead);
            case RangeParseResult.Partial(HttpByteRange range) ->
                sendPartial(out, source, range, totalLength, acceptRanges, isHead);
            case RangeParseResult.Unsatisfiable() -> writeStatusOnly(
                    out,
                    416,
                    "Range Not Satisfiable",
                    Map.of(
                            "Content-Type", source.contentType(),
                            "Cache-Control", "no-store",
                            "Accept-Ranges", acceptRanges,
                            "Content-Range", "bytes */" + totalLength));
            case RangeParseResult.Invalid ignored -> sendFull(out, source, totalLength, acceptRanges, isHead);
        }
    }

    private void sendFull(
            OutputStream out, SeekableAudioSource source, long totalLength, String acceptRanges, boolean isHead)
            throws IOException {
        writeResponseHeaders(out, 200, "OK", source.contentType(), acceptRanges, totalLength, null);
        out.flush();
        if (!isHead) {
            streamSlice(out, source, 0L, totalLength);
        }
    }

    private void sendPartial(
            OutputStream out,
            SeekableAudioSource source,
            HttpByteRange range,
            long totalLength,
            String acceptRanges,
            boolean isHead)
            throws IOException {
        long contentLength = range.contentLength();
        String contentRange = "bytes " + range.startInclusive() + "-" + range.endInclusive() + "/" + totalLength;
        writeResponseHeaders(out, 206, "Partial Content", source.contentType(), acceptRanges, contentLength, contentRange);
        out.flush();
        if (!isHead) {
            streamSlice(out, source, range.startInclusive(), contentLength);
        }
    }

    private void streamSlice(OutputStream out, SeekableAudioSource source, long startOffset, long totalBytes)
            throws IOException {
        long cursor = startOffset;
        long remaining = totalBytes;
        while (remaining > 0 && !closed) {
            int toRead = (int) Math.min(remaining, config.readChunkSizeBytes());
            RangeSlice slice = source.readRange(new ByteRange(cursor, toRead));
            if (slice.length() == 0) {
                break;
            }
            out.write(slice.data());
            cursor += slice.length();
            remaining -= slice.length();
        }
        out.flush();
    }

    private static void writeStatusOnly(
            OutputStream out, int statusCode, String reason, Map<String, String> extraHeaders) throws IOException {
        StringBuilder sb = new StringBuilder(160);
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n");
        for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
            sb.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
        }
        sb.append("Content-Length: 0\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static void writeReply(OutputStream out, HttpReply reply, boolean isHead) throws IOException {
        byte[] body = reply.body() == null ? new byte[0] : reply.body();
        StringBuilder sb = new StringBuilder(192);
        sb.append("HTTP/1.1 ").append(reply.statusCode()).append(' ').append(reply.reason()).append("\r\n");
        sb.append("Content-Type: ").append(reply.contentType()).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        if (!isHead && body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static byte[] readRequestBody(InputStream in, String contentLengthHeader) throws IOException {
        if (contentLengthHeader == null || contentLengthHeader.isBlank()) {
            return new byte[0];
        }
        int length;
        try {
            length = Integer.parseInt(contentLengthHeader.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
        if (length < 0 || length > MAX_BODY_BYTES) {
            return null;
        }
        byte[] buffer = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(buffer, offset, length - offset);
            if (n == -1) {
                break;
            }
            offset += n;
        }
        return offset == length ? buffer : java.util.Arrays.copyOf(buffer, offset);
    }

    private static String extractQuery(String rawTarget) {
        int q = rawTarget.indexOf('?');
        if (q < 0) {
            return "";
        }
        int hash = rawTarget.indexOf('#', q);
        return hash >= 0 ? rawTarget.substring(q + 1, hash) : rawTarget.substring(q + 1);
    }

    private static void writeResponseHeaders(
            OutputStream out,
            int statusCode,
            String reason,
            String contentType,
            String acceptRanges,
            long contentLength,
            String contentRange)
            throws IOException {
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Accept-Ranges: ").append(acceptRanges).append("\r\n");
        if (contentRange != null) {
            sb.append("Content-Range: ").append(contentRange).append("\r\n");
        }
        sb.append("Content-Length: ").append(contentLength).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private static Map<String, String> readHeaders(InputStream in) throws IOException {
        Map<String, String> headers = new HashMap<>();
        int count = 0;
        while (true) {
            String line = readLineAscii(in);
            if (line == null || line.isEmpty()) {
                return headers;
            }
            if (++count > MAX_HEADER_COUNT) {
                return null;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            headers.put(name, value);
        }
    }

    private static String readLineAscii(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(64);
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) {
                return sb.isEmpty() ? null : sb.toString();
            }
            if (b == '\n') {
                if (prev == '\r' && !sb.isEmpty()) {
                    sb.setLength(sb.length() - 1);
                }
                return sb.toString();
            }
            if (sb.length() >= MAX_HEADER_LINE_LENGTH) {
                throw new IOException("HTTP header line too long");
            }
            sb.append((char) (b & 0xFF));
            prev = b;
        }
    }

    private boolean constantTimeTokenEquals(String candidateToken) {
        if (candidateToken == null) {
            return false;
        }
        byte[] candidateBytes = candidateToken.getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(pathTokenBytes, candidateBytes);
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("LoopbackProxyServer is already closed");
        }
    }

    private static String stripQueryAndFragment(String rawTarget) {
        int end = rawTarget.length();
        int q = rawTarget.indexOf('?');
        if (q >= 0 && q < end) {
            end = q;
        }
        int hash = rawTarget.indexOf('#');
        if (hash >= 0 && hash < end) {
            end = hash;
        }
        return rawTarget.substring(0, end);
    }

    private static String[] splitPathSegments(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || "/".equals(rawPath)) {
            return new String[0];
        }
        String stripped = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        return stripped.split("/");
    }

    private static String generateToken() {
        byte[] bytes = new byte[16];
        SECURE_RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }
}
