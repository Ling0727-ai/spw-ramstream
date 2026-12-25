package com.ramstream.webui;

import com.ramstream.cache.CacheData.CacheStats;
import com.ramstream.cache.CachingAudioSource;
import com.ramstream.cache.LruChunkCache;
import com.ramstream.common.config.SourceConfigStore;
import com.ramstream.common.config.SourceConfigStore.StoredSource;
import com.ramstream.common.json.MiniJson;
import com.ramstream.metadata.RangeTagParser;
import com.ramstream.metadata.TagData.AudioMetadata;
import com.ramstream.proxy.LoopbackProxyServer;
import com.ramstream.source.shared.RemoteSourceData.RemoteEntry;
import com.ramstream.source.shared.SeekableAudioSource;
import com.ramstream.source.smb.SmbClientSession;
import com.ramstream.source.webdav.WebDavClient;
import java.io.Closeable;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本机回环管理路由处理器（复用 LoopbackProxyServer 的随机 Token 安全边界）。
 * 负责处理 /ui 与 /api/* 请求，绝不向前端或日志泄漏明文密码。
 */
public final class ManagementHandler implements Closeable {

    public record HttpReply(int statusCode, String reason, String contentType, byte[] body) {
        public static HttpReply json(int statusCode, String reason, Object payload) {
            return new HttpReply(
                    statusCode,
                    reason,
                    "application/json; charset=utf-8",
                    MiniJson.stringify(payload).getBytes(StandardCharsets.UTF_8));
        }

        public static HttpReply html(String html) {
            return new HttpReply(
                    200, "OK", "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
        }
    }

    public interface NativePlaybackSink {
        boolean play(String id, String title, String artist, String album, String loopbackUrl);

        String status();

        static NativePlaybackSink disabled() {
            return new NativePlaybackSink() {
                @Override
                public boolean play(String id, String title, String artist, String album, String loopbackUrl) {
                    return false;
                }

                @Override
                public String status() {
                    return "未连接";
                }
            };
        }
    }

    private final SourceConfigStore configStore;
    private final LruChunkCache cache;
    private final LoopbackProxyServer proxyServer;
    private final NativePlaybackSink nativePlaybackSink;
    private final RangeTagParser tagParser = new RangeTagParser();
    private final ConcurrentHashMap<String, SmbClientSession> smbSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, WebDavClient> webDavClients = new ConcurrentHashMap<>();
    private volatile SeekableAudioSource activeRemoteSource;

    public ManagementHandler(SourceConfigStore configStore, LruChunkCache cache, LoopbackProxyServer proxyServer) {
        this(configStore, cache, proxyServer, NativePlaybackSink.disabled());
    }

    public ManagementHandler(
            SourceConfigStore configStore,
            LruChunkCache cache,
            LoopbackProxyServer proxyServer,
            NativePlaybackSink nativePlaybackSink) {
        this.configStore = Objects.requireNonNull(configStore, "configStore must not be null");
        this.cache = Objects.requireNonNull(cache, "cache must not be null");
        this.proxyServer = Objects.requireNonNull(proxyServer, "proxyServer must not be null");
        this.nativePlaybackSink = Objects.requireNonNull(nativePlaybackSink, "nativePlaybackSink must not be null");
    }

    public boolean canHandle(String[] segments) {
        return segments.length >= 2 && ("ui".equals(segments[1]) || "api".equals(segments[1]));
    }

    public HttpReply handle(String method, String[] segments, String rawQuery, byte[] bodyBytes) {
        try {
            if ("ui".equals(segments[1]) && ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))) {
                return HttpReply.html(ManagementPage.html());
            }
            if (segments.length < 3 || !"api".equals(segments[1])) {
                return error(404, "Not Found", "Unknown endpoint");
            }
            String resource = segments[2];
            if ("status".equals(resource) && "GET".equalsIgnoreCase(method)) {
                return handleStatus();
            }
            if ("sources".equals(resource)) {
                return handleSources(method, segments, bodyBytes);
            }
            if ("browse".equals(resource) && "GET".equalsIgnoreCase(method)) {
                return handleBrowse(parseQuery(rawQuery));
            }
            if ("play".equals(resource) && "POST".equalsIgnoreCase(method)) {
                return handlePlay(bodyBytes);
            }
            return error(404, "Not Found", "Unknown API endpoint");
        } catch (IllegalArgumentException ex) {
            return error(400, "Bad Request", ex.getMessage());
        } catch (Exception ex) {
            return error(500, "Internal Server Error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
    }

    private HttpReply handleStatus() {
        CacheStats stats = cache.stats();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("port", proxyServer.port());
        payload.put("chunkSizeBytes", cache.chunkSizeBytes());
        payload.put("maxMemoryBytes", cache.maxMemoryBytes());
        payload.put("hits", stats.hits());
        payload.put("misses", stats.misses());
        payload.put("coalesced", stats.coalesced());
        payload.put("evictions", stats.evictions());
        payload.put("currentBytes", stats.currentBytes());
        payload.put("entryCount", stats.entryCount());
        payload.put("spwHookStatus", nativePlaybackSink.status());
        return HttpReply.json(200, "OK", payload);
    }

    private HttpReply handleSources(String method, String[] segments, byte[] bodyBytes) throws IOException {
        if ("GET".equalsIgnoreCase(method) && segments.length == 3) {
            List<Map<String, Object>> publicSources = new ArrayList<>();
            for (StoredSource s : configStore.loadAll()) {
                publicSources.add(s.toPublicMap());
            }
            return HttpReply.json(200, "OK", Map.of("sources", publicSources));
        }
        if ("POST".equalsIgnoreCase(method) && segments.length == 3) {
            String json = new String(bodyBytes, StandardCharsets.UTF_8);
            Map<String, Object> map = MiniJson.parseObject(json);
            StoredSource saved = configStore.upsert(SourceConfigStore.fromMap(map));
            evictCachedClient(saved.id());
            return HttpReply.json(200, "OK", Map.of("source", saved.toPublicMap()));
        }
        if ("DELETE".equalsIgnoreCase(method) && segments.length == 4) {
            String id = URLDecoder.decode(segments[3], StandardCharsets.UTF_8);
            boolean deleted = configStore.deleteById(id);
            evictCachedClient(id);
            if (!deleted) {
                return error(404, "Not Found", "Source not found: " + id);
            }
            return HttpReply.json(200, "OK", Map.of("deleted", true));
        }
        return error(405, "Method Not Allowed", "Unsupported method for /api/sources");
    }

    private HttpReply handleBrowse(Map<String, String> query) throws IOException {
        String sourceId = query.getOrDefault("sourceId", "");
        String path = query.getOrDefault("path", "/");
        if (sourceId.isBlank()) {
            return error(400, "Bad Request", "sourceId is required");
        }
        StoredSource source = configStore.findById(sourceId);
        if (source == null) {
            return error(404, "Not Found", "Source not found: " + sourceId);
        }

        List<RemoteEntry> entries = "webdav".equals(source.type())
                ? getOrCreateWebDav(source).listDirectory(path)
                : getOrCreateSmb(source).listDirectory(path);

        List<Map<String, Object>> payloadEntries = new ArrayList<>(entries.size());
        for (RemoteEntry e : entries) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", e.name());
            item.put("path", e.path());
            item.put("directory", e.directory());
            item.put("contentLength", e.contentLength());
            item.put("contentType", e.contentType());
            payloadEntries.add(item);
        }
        return HttpReply.json(200, "OK", Map.of("entries", payloadEntries));
    }

    private HttpReply handlePlay(byte[] bodyBytes) throws IOException {
        Map<String, Object> map = MiniJson.parseObject(new String(bodyBytes, StandardCharsets.UTF_8));
        String sourceId = str(map, "sourceId");
        String name = str(map, "name");
        String path = str(map, "path");
        long contentLength = longVal(map, "contentLength", -1L);
        String contentType = str(map, "contentType");

        StoredSource source = configStore.findById(sourceId);
        if (source == null) {
            return error(404, "Not Found", "Source not found: " + sourceId);
        }

        RemoteEntry entry = new RemoteEntry(name, path, false, contentLength, contentType);
        SeekableAudioSource remote = "webdav".equals(source.type())
                ? getOrCreateWebDav(source).openAudio(entry)
                : getOrCreateSmb(source).openAudio(entry);

        CachingAudioSource cached = new CachingAudioSource(remote, cache, true);
        closeActiveSource();
        activeRemoteSource = cached;

        String streamUrl = proxyServer.registerSource(cached);
        AudioMetadata metadata = tagParser.parse(cached);
        boolean playedInSpw = nativePlaybackSink.play(
                cached.sourceId(),
                metadata.title(),
                metadata.artist(),
                metadata.album(),
                streamUrl);

        Map<String, Object> metaMap = new LinkedHashMap<>();
        metaMap.put("title", metadata.title());
        metaMap.put("artist", metadata.artist());
        metaMap.put("album", metadata.album());
        metaMap.put("format", metadata.format());
        metaMap.put("fileSizeBytes", metadata.fileSizeBytes());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("streamUrl", streamUrl);
        result.put("metadata", metaMap);
        result.put("playedInSpw", playedInSpw);
        result.put("spwHookStatus", nativePlaybackSink.status());
        return HttpReply.json(200, "OK", result);
    }

    private WebDavClient getOrCreateWebDav(StoredSource source) throws IOException {
        WebDavClient existing = webDavClients.get(source.id());
        if (existing != null) {
            return existing;
        }
        WebDavClient created = WebDavClient.create(source.toWebDavConfig());
        WebDavClient race = webDavClients.putIfAbsent(source.id(), created);
        return race != null ? race : created;
    }

    private SmbClientSession getOrCreateSmb(StoredSource source) {
        return smbSessions.computeIfAbsent(source.id(), id -> new SmbClientSession(source.toSmbConfig()));
    }

    private void evictCachedClient(String id) {
        webDavClients.remove(id);
        SmbClientSession smb = smbSessions.remove(id);
        if (smb != null) {
            smb.close();
        }
    }

    private void closeActiveSource() {
        SeekableAudioSource prev = activeRemoteSource;
        activeRemoteSource = null;
        if (prev != null) {
            proxyServer.unregisterSource(prev.sourceId());
            try {
                prev.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void close() {
        closeActiveSource();
        webDavClients.clear();
        for (SmbClientSession session : smbSessions.values()) {
            session.close();
        }
        smbSessions.clear();
    }

    private static HttpReply error(int status, String reason, String message) {
        return HttpReply.json(status, reason, Map.of("error", message == null ? reason : message));
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return map;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                map.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
            } else {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static String str(Map<String, Object> map, String key) {
        Object val = map.get(key);
        return val == null ? "" : String.valueOf(val);
    }

    private static long longVal(Map<String, Object> map, String key, long defaultValue) {
        Object val = map.get(key);
        if (val instanceof Number n) {
            return n.longValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }
}
