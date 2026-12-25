package com.ramstream.source.webdav;

import com.ramstream.source.http.HttpClientFactory;
import com.ramstream.source.http.HttpSourceFactory;
import com.ramstream.source.shared.RemoteSourceData.RemoteEntry;
import com.ramstream.source.shared.RemoteSourceData.RemoteSourceConfig;
import com.ramstream.source.shared.SeekableAudioSource;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Objects;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * WebDAV 客户端：PROPFIND Depth: 1 懒加载目录浏览，音频读取复用 HttpSourceFactory（支持 Range/206 与降级）。
 */
public final class WebDavClient {

    private static final MediaType XML_MEDIA_TYPE = MediaType.get("application/xml; charset=utf-8");
    private static final RequestBody PROPFIND_BODY = RequestBody.create(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:displayname/>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:getcontenttype/>
              </d:prop>
            </d:propfind>
            """,
            XML_MEDIA_TYPE);

    private final RemoteSourceConfig config;
    private final OkHttpClient client;

    public WebDavClient(RemoteSourceConfig config, OkHttpClient client) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.client = Objects.requireNonNull(client, "client must not be null");
    }

    public static WebDavClient create(RemoteSourceConfig config) throws IOException {
        return new WebDavClient(config, HttpClientFactory.create(config));
    }

    /**
     * 懒加载列出指定目录的直接子项（Depth: 1），不下载任何音频文件内容。
     */
    public List<RemoteEntry> listDirectory(String relativePath) throws IOException {
        URI targetUri = resolveUri(relativePath);
        return executePropfind(targetUri, 0);
    }

    private List<RemoteEntry> executePropfind(URI targetUri, int redirectDepth) throws IOException {
        if (redirectDepth > 3) {
            throw new IOException("Too many WebDAV PROPFIND redirects for " + targetUri.getPath());
        }
        Request request = new Request.Builder()
                .url(targetUri.toString())
                .method("PROPFIND", PROPFIND_BODY)
                .header("Depth", "1")
                .build();

        // 禁用隐式重定向，防止 301/302 把 PROPFIND 变成 GET 并丢失 Depth: 1
        OkHttpClient noRedirectClient = client.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();

        try (Response response = noRedirectClient.newCall(request).execute()) {
            int code = response.code();
            if (code == 301 || code == 302 || code == 307 || code == 308) {
                String location = response.header("Location");
                if (location == null || location.isBlank()) {
                    throw new IOException("WebDAV redirect missing Location header (HTTP " + code + ")");
                }
                URI redirected = targetUri.resolve(location);
                if ("https".equalsIgnoreCase(targetUri.getScheme())
                        && "http".equalsIgnoreCase(redirected.getScheme())) {
                    throw new IOException("Refused insecure HTTPS to HTTP WebDAV redirect");
                }
                return executePropfind(redirected, redirectDepth + 1);
            }
            if (code != 207 && !response.isSuccessful()) {
                throw new IOException("WebDAV PROPFIND failed with HTTP " + code);
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("WebDAV PROPFIND returned empty body");
            }
            return WebDavXmlParser.parseMultiStatus(body.byteStream(), targetUri.getPath());
        }
    }

    /**
     * 打开远端音频文件，返回按需读取的 SeekableAudioSource（不下载整文件）。
     */
    public SeekableAudioSource openAudio(RemoteEntry entry) throws IOException {
        Objects.requireNonNull(entry, "entry must not be null");
        if (entry.directory()) {
            throw new IllegalArgumentException("Cannot open directory as audio source: " + entry.name());
        }
        URI fileUri = buildEncodedUri(config.baseUri(), entry.path(), false);
        String sourceId = config.id() + ":" + entry.path();
        return HttpSourceFactory.open(sourceId, entry.name(), fileUri, client, null);
    }

    private URI resolveUri(String relativePath) throws IOException {
        String basePath = config.baseUri().getPath();
        if (basePath == null || basePath.isBlank()) {
            basePath = "/";
        }
        if (relativePath == null || relativePath.isBlank() || "/".equals(relativePath)) {
            return buildEncodedUri(config.baseUri(), basePath, true);
        }
        if (relativePath.startsWith("/")) {
            return buildEncodedUri(config.baseUri(), relativePath, true);
        }
        String joined = basePath.endsWith("/") ? basePath + relativePath : basePath + "/" + relativePath;
        return buildEncodedUri(config.baseUri(), joined, true);
    }

    /**
     * 使用多参 URI 构造函数对包含中文、日文、空格、【】等字符的解码路径进行安全百分号编码。
     */
    static URI buildEncodedUri(URI baseUri, String decodedPath, boolean trailingSlash) throws IOException {
        String normalized = decodedPath == null || decodedPath.isBlank() ? "/" : decodedPath;
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        if (trailingSlash && !normalized.endsWith("/")) {
            normalized = normalized + "/";
        }
        try {
            return new URI(
                    baseUri.getScheme(),
                    baseUri.getAuthority(),
                    normalized,
                    null,
                    null);
        } catch (URISyntaxException ex) {
            throw new IOException("Invalid WebDAV path: " + normalized, ex);
        }
    }
}
