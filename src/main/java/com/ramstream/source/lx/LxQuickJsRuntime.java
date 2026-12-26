package com.ramstream.source.lx;

import com.ramstream.common.json.MiniJson;
import com.ramstream.source.lx.LxScriptData.LxScriptEntry;
import com.ramstream.source.online.OnlineTrackData.OnlineTrack;
import io.roastedroot.quickjs4j.core.Builtins;
import io.roastedroot.quickjs4j.core.Engine;
import io.roastedroot.quickjs4j.core.Runner;
import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 基于 QuickJS4J（纯 Java 字节码 QuickJS，零 native DLL，完整 ES2020 / async-await）的 LX 自定义音源宿主。
 *
 * <p>线程模型：所有 QuickJS 调用严格串行绑定到单一 daemon 线程。
 * HTTP 请求由 Java OkHttpClient 代发，JS ↔ Java 边界统一走 JSON 字符串。
 */
public final class LxQuickJsRuntime implements Closeable {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");

    private final OkHttpClient httpClient;
    private final ExecutorService jsExecutor;
    private final ConcurrentHashMap<String, CompletableFuture<String>> pendingRequests = new ConcurrentHashMap<>();
    private final AtomicLong reqSeq = new AtomicLong();

    private Runner runner;
    private volatile LxScriptEntry activeScript;
    private volatile String supportedSourcesSummary = "";
    private volatile boolean debugHttpEnabled;
    private volatile boolean closed;

    public void setDebugHttpEnabled(boolean enabled) {
        this.debugHttpEnabled = enabled;
    }

    public boolean isDebugHttpEnabled() {
        return debugHttpEnabled;
    }

    public LxQuickJsRuntime(OkHttpClient httpClient) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.jsExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "spw-ramstream-lx-quickjs");
            thread.setDaemon(true);
            return thread;
        });
    }

    public LxScriptEntry activeScript() {
        return activeScript;
    }

    public String supportedSourcesSummary() {
        return supportedSourcesSummary;
    }

    public void loadScript(LxScriptEntry entry, String scriptContent) throws IOException {
        Objects.requireNonNull(entry, "entry must not be null");
        Objects.requireNonNull(scriptContent, "scriptContent must not be null");
        ensureOpen();
        CompletableFuture<Void> ready = new CompletableFuture<>();
        jsExecutor.submit(() -> {
            try {
                destroyRunner();
                Runner next = createRunner(entry, scriptContent);
                next.compileAndExec(BOOTSTRAP_JS);
                next.compileAndExec(scriptContent);
                runner = next;
                activeScript = entry;
                ready.complete(null);
            } catch (Throwable ex) {
                destroyRunner();
                ready.completeExceptionally(ex);
            }
        });
        await(ready, 30, "加载 LX 音源脚本超时");
    }

    public URI resolveMusicUrl(OnlineTrack track, String quality) throws IOException {
        Objects.requireNonNull(track, "track must not be null");
        ensureOpen();
        if (activeScript == null) {
            throw new IOException("尚未加载任何 LX 自定义音源脚本");
        }
        String reqId = "req-" + reqSeq.incrementAndGet();
        CompletableFuture<String> future = new CompletableFuture<>();
        pendingRequests.put(reqId, future);

        Map<String, Object> musicInfo = new LinkedHashMap<>();
        musicInfo.put("id", track.songId());
        musicInfo.put("songmid", track.songId());
        musicInfo.put("hash", track.songId());
        musicInfo.put("name", track.title());
        musicInfo.put("singer", track.artist());
        musicInfo.put("albumName", track.album());
        musicInfo.put("albumId", track.extraHash());
        musicInfo.put("interval", formatDuration(track.durationMs()));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reqId", reqId);
        payload.put("source", track.platform().lxKey());
        payload.put("action", "musicUrl");
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("type", quality == null || quality.isBlank() ? "320k" : quality);
        info.put("musicInfo", musicInfo);
        payload.put("info", info);

        String payloadLiteral = MiniJson.stringify(MiniJson.stringify(payload));
        jsExecutor.submit(() -> {
            Runner current = runner;
            if (current == null || closed) {
                future.completeExceptionally(new IOException("LX 音源运行时已关闭"));
                return;
            }
            try {
                current.compileAndExec("globalThis.__lxDispatch(" + payloadLiteral + ");");
            } catch (Throwable ex) {
                future.completeExceptionally(new IOException("调用 LX 脚本失败: " + ex.getMessage(), ex));
            }
        });

        try {
            String urlStr = await(future, 25, "LX 音源解析播放链接超时");
            if (urlStr == null || urlStr.isBlank() || (!urlStr.startsWith("http://") && !urlStr.startsWith("https://"))) {
                throw new IOException("LX 音源返回了无效链接");
            }
            return URI.create(urlStr.trim());
        } finally {
            pendingRequests.remove(reqId);
        }
    }

    private Runner createRunner(LxScriptEntry entry, String rawScript) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("name", entry.name());
        meta.put("version", entry.version());
        meta.put("description", entry.description());
        meta.put("author", "");
        meta.put("homepage", "");
        meta.put("rawScript", rawScript);
        String metaJson = MiniJson.stringify(meta);

        Builtins builtins = Builtins.builder("lx_host")
                .addStringToVoid("inited", sources -> supportedSourcesSummary = sources == null ? "" : sources)
                .addStringToVoid("complete", json -> {
                    try {
                        Map<String, Object> map = MiniJson.parseObject(json);
                        String reqId = str(map.get("reqId"));
                        boolean ok = Boolean.TRUE.equals(map.get("ok"));
                        String value = str(map.get("value"));
                        CompletableFuture<String> future = pendingRequests.remove(reqId);
                        if (future != null) {
                            if (ok) {
                                future.complete(value);
                            } else {
                                future.completeExceptionally(new IOException(value.isBlank() ? "LX 音源解析失败" : value));
                            }
                        }
                    } catch (RuntimeException ignored) {
                    }
                })
                .addVoidToString("scriptMeta", () -> metaJson)
                .addStringToString("httpRequest", this::executeHostHttpRequest)
                .addStringToString("md5", text -> {
                    try {
                        byte[] digest = MessageDigest.getInstance("MD5")
                                .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
                        return HEX.formatHex(digest);
                    } catch (Exception ex) {
                        return "";
                    }
                })
                .addIntToString("randomHex", size -> {
                    int safe = size == null ? 16 : Math.max(1, Math.min(256, size));
                    byte[] buf = new byte[safe];
                    RANDOM.nextBytes(buf);
                    return HEX.formatHex(buf);
                })
                .addStringToString("base64Encode", text ->
                        Base64.getEncoder().encodeToString((text == null ? "" : text).getBytes(StandardCharsets.UTF_8)))
                .addStringToString("base64EncodeLatin1", text ->
                        Base64.getEncoder().encodeToString((text == null ? "" : text).getBytes(StandardCharsets.ISO_8859_1)))
                .addStringToString("base64Decode", b64 -> {
                    try {
                        return new String(Base64.getDecoder().decode(b64 == null ? "" : b64), StandardCharsets.UTF_8);
                    } catch (IllegalArgumentException ex) {
                        return "";
                    }
                })
                .addStringToString("base64DecodeLatin1", b64 -> {
                    try {
                        return new String(Base64.getDecoder().decode(b64 == null ? "" : b64), StandardCharsets.ISO_8859_1);
                    } catch (IllegalArgumentException ex) {
                        return "";
                    }
                })
                .addStringToString("hexEncodeFromBase64", b64 -> {
                    try {
                        return HEX.formatHex(Base64.getDecoder().decode(b64 == null ? "" : b64));
                    } catch (IllegalArgumentException ex) {
                        return "";
                    }
                })
                .addStringToString("base64EncodeFromHex", hex -> {
                    try {
                        return Base64.getEncoder().encodeToString(HEX.parseHex(hex == null ? "" : hex));
                    } catch (IllegalArgumentException ex) {
                        return "";
                    }
                })
                .addStringToString("aesEncrypt", this::executeAesEncrypt)
                .addStringToString("rsaEncrypt", this::executeRsaEncrypt)
                .addStringToString("zlibInflate", this::executeZlibInflate)
                .addStringToString("zlibDeflate", this::executeZlibDeflate)
                .build();

        Engine engine = Engine.builder().addBuiltins(builtins).build();
        return Runner.builder().withEngine(engine).build();
    }

    private String executeHostHttpRequest(String reqJson) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, Object> req = MiniJson.parseObject(reqJson);
            String url = str(req.get("url"));
            String method = str(req.get("method"));
            if (method.isEmpty()) {
                method = "GET";
            }
            Request.Builder builder = new Request.Builder().url(url);
            Object headersObj = req.get("headers");
            if (headersObj instanceof Map<?, ?> headers) {
                for (Map.Entry<?, ?> entry : headers.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        builder.header(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                    }
                }
            }
            Object bodyObj = req.get("body");
            if ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)) {
                String contentType = "";
                if (headersObj instanceof Map<?, ?> headers) {
                    for (Map.Entry<?, ?> entry : headers.entrySet()) {
                        if (entry.getKey() != null && "content-type".equalsIgnoreCase(String.valueOf(entry.getKey()))) {
                            contentType = entry.getValue() == null ? "" : String.valueOf(entry.getValue());
                        }
                    }
                }
                MediaType mediaType = contentType.isBlank() ? JSON_MEDIA : MediaType.parse(contentType);
                if (mediaType == null) {
                    mediaType = JSON_MEDIA;
                }
                byte[] bodyBytes = new byte[0];
                if (bodyObj instanceof Map<?, ?> bm && Boolean.TRUE.equals(bm.get("__lxBuf"))) {
                    bodyBytes = Base64.getDecoder().decode(str(bm.get("b64")));
                } else if (bodyObj instanceof Map<?, ?> bm && contentType.toLowerCase().contains("x-www-form-urlencoded")) {
                    StringBuilder form = new StringBuilder();
                    for (Map.Entry<?, ?> entry : bm.entrySet()) {
                        if (form.length() > 0) {
                            form.append('&');
                        }
                        form.append(java.net.URLEncoder.encode(String.valueOf(entry.getKey()), StandardCharsets.UTF_8))
                                .append('=')
                                .append(java.net.URLEncoder.encode(
                                        entry.getValue() == null ? "" : String.valueOf(entry.getValue()),
                                        StandardCharsets.UTF_8));
                    }
                    bodyBytes = form.toString().getBytes(StandardCharsets.UTF_8);
                } else {
                    String bodyStr = bodyObj == null
                            ? ""
                            : (bodyObj instanceof String s ? s : MiniJson.stringify(bodyObj));
                    bodyBytes = bodyStr.getBytes(StandardCharsets.UTF_8);
                }
                if (debugHttpEnabled) {
                    appendDebugPacketLog(
                            "REQ",
                            method,
                            url,
                            String.valueOf(headersObj),
                            new String(bodyBytes, StandardCharsets.UTF_8));
                }
                builder.method(method.toUpperCase(), RequestBody.create(bodyBytes, mediaType));
            } else {
                if (debugHttpEnabled) {
                    appendDebugPacketLog("REQ", method, url, String.valueOf(headersObj), "");
                }
                builder.method(method.toUpperCase(), null);
            }

            try (Response response = httpClient.newCall(builder.build()).execute()) {
                ResponseBody body = response.body();
                String bodyText = body == null ? "" : body.string();
                Map<String, String> respHeaders = new LinkedHashMap<>();
                for (String name : response.headers().names()) {
                    respHeaders.put(name.toLowerCase(), response.header(name));
                }
                result.put("error", null);
                result.put("statusCode", response.code());
                result.put("headers", respHeaders);
                result.put("body", bodyText);
                if (debugHttpEnabled) {
                    appendDebugPacketLog(
                            "RESP " + response.code(),
                            method,
                            url,
                            String.valueOf(respHeaders),
                            bodyText);
                }
                String bodyKind = bodyObj == null ? "null" : bodyObj.getClass().getSimpleName();
                String bodyKeys = "[]";
                if (bodyObj instanceof Map<?, ?> bm) {
                    StringBuilder sk = new StringBuilder("[");
                    int count = 0;
                    for (Map.Entry<?, ?> entry : bm.entrySet()) {
                        if (count++ >= 10) {
                            break;
                        }
                        if (count > 1) {
                            sk.append(", ");
                        }
                        Object val = entry.getValue();
                        String desc = val == null
                                ? "null"
                                : (val instanceof String s ? "String(" + s.length() + ")" : val.getClass().getSimpleName());
                        sk.append(entry.getKey()).append(':').append(desc);
                    }
                    bodyKeys = sk.append(']').toString();
                }
                String reqKeys = headersObj instanceof Map<?, ?> hm ? String.valueOf(hm.keySet()) : "[]";
                String reqCt = "";
                if (headersObj instanceof Map<?, ?> hm) {
                    Object ctVal = hm.get("Content-Type");
                    if (ctVal == null) {
                        ctVal = hm.get("content-type");
                    }
                    reqCt = ctVal == null ? "" : String.valueOf(ctVal);
                }
                appendDiagLog(
                        method,
                        url,
                        response.code(),
                        bodyText.length(),
                        "reqBodyKind=" + bodyKind + " reqBodyKeys=" + bodyKeys
                                + " reqCt=" + reqCt + " reqHeaders=" + reqKeys);
            }
        } catch (Throwable ex) {
            String errMsg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            result.put("error", errMsg);
            result.put("statusCode", 0);
            result.put("headers", Map.of());
            result.put("body", "");
            appendDiagLog("ERR", reqJson, 0, 0, errMsg);
        }
        return MiniJson.stringify(result);
    }

    private static void appendDebugPacketLog(
            String phase, String method, String url, String headers, String body) {
        try {
            java.nio.file.Path logPath = java.nio.file.Path.of(
                    System.getProperty("user.home"), ".spw-ramstream", "lx-http-debug.log");
            java.nio.file.Files.createDirectories(logPath.getParent());
            String truncatedBody = body.length() > 4096 ? body.substring(0, 4096) + "...(truncated)" : body;
            String block = "=== " + java.time.Instant.now() + " [" + phase + "] " + method + " " + url + " ===\n"
                    + "Headers: " + headers + "\n"
                    + "Body: " + truncatedBody + "\n\n";
            java.nio.file.Files.writeString(
                    logPath,
                    block,
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }

    private static void appendDiagLog(String method, String urlOrRaw, int status, int bodyLen, String err) {
        try {
            String host = "";
            try {
                host = URI.create(urlOrRaw).getHost();
            } catch (Exception ignored) {
            }
            java.nio.file.Path logPath = java.nio.file.Path.of(
                    System.getProperty("user.home"), ".spw-ramstream", "lx-http.log");
            java.nio.file.Files.createDirectories(logPath.getParent());
            String line = java.time.Instant.now() + " " + method + " host=" + (host == null ? "?" : host)
                    + " status=" + status + " bodyLen=" + bodyLen
                    + (err != null ? " err=" + err : "") + "\n";
            java.nio.file.Files.writeString(
                    logPath,
                    line,
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }

    private String executeAesEncrypt(String json) {
        try {
            Map<String, Object> req = MiniJson.parseObject(json);
            byte[] data = Base64.getDecoder().decode(str(req.get("data")));
            byte[] key = Base64.getDecoder().decode(str(req.get("key")));
            String ivB64 = str(req.get("iv"));
            String modeRaw = str(req.get("mode")).toLowerCase();
            boolean isEcb = modeRaw.contains("ecb");
            String transformation = isEcb ? "AES/ECB/PKCS5Padding" : "AES/CBC/PKCS5Padding";
            Cipher cipher = Cipher.getInstance(transformation);
            SecretKeySpec keySpec = new SecretKeySpec(key, "AES");
            if (isEcb) {
                cipher.init(Cipher.ENCRYPT_MODE, keySpec);
            } else {
                byte[] iv = ivB64.isEmpty() ? new byte[16] : Base64.getDecoder().decode(ivB64);
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, new IvParameterSpec(iv));
            }
            return Base64.getEncoder().encodeToString(cipher.doFinal(data));
        } catch (Exception ex) {
            throw new RuntimeException("AES encrypt failed: " + ex.getMessage(), ex);
        }
    }

    private String executeRsaEncrypt(String json) {
        try {
            Map<String, Object> req = MiniJson.parseObject(json);
            byte[] data = Base64.getDecoder().decode(str(req.get("data")));
            // 对齐 ikun-music-desktop preload.js：左侧补零至 128 字节，RSA_NO_PADDING
            if (data.length < 128) {
                byte[] padded = new byte[128];
                System.arraycopy(data, 0, padded, 128 - data.length, data.length);
                data = padded;
            }
            String pem = str(req.get("key"))
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] der = Base64.getDecoder().decode(pem);
            PublicKey pubKey = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
            Cipher cipher = Cipher.getInstance("RSA/ECB/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, pubKey);
            return Base64.getEncoder().encodeToString(cipher.doFinal(data));
        } catch (Exception ex) {
            throw new RuntimeException("RSA encrypt failed: " + ex.getMessage(), ex);
        }
    }

    private String executeZlibInflate(String b64) {
        try {
            byte[] input = Base64.getDecoder().decode(b64 == null ? "" : b64);
            Inflater inflater = new Inflater();
            inflater.setInput(input);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            while (!inflater.finished()) {
                int count = inflater.inflate(buf);
                if (count == 0 && inflater.needsInput()) {
                    break;
                }
                out.write(buf, 0, count);
            }
            inflater.end();
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (Exception ex) {
            throw new RuntimeException("zlib inflate failed: " + ex.getMessage(), ex);
        }
    }

    private String executeZlibDeflate(String b64) {
        try {
            byte[] input = Base64.getDecoder().decode(b64 == null ? "" : b64);
            Deflater deflater = new Deflater();
            deflater.setInput(input);
            deflater.finish();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            while (!deflater.finished()) {
                int count = deflater.deflate(buf);
                out.write(buf, 0, count);
            }
            deflater.end();
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (Exception ex) {
            throw new RuntimeException("zlib deflate failed: " + ex.getMessage(), ex);
        }
    }

    private void destroyRunner() {
        Runner current = runner;
        runner = null;
        if (current != null) {
            try {
                current.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("LxQuickJsRuntime is closed");
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (CompletableFuture<String> f : pendingRequests.values()) {
            f.completeExceptionally(new IOException("LxQuickJsRuntime closed"));
        }
        pendingRequests.clear();
        jsExecutor.submit(this::destroyRunner);
        jsExecutor.shutdownNow();
    }

    private static <T> T await(CompletableFuture<T> future, long seconds, String timeoutMsg) throws IOException {
        try {
            return future.get(seconds, TimeUnit.SECONDS);
        } catch (TimeoutException ex) {
            throw new IOException(timeoutMsg, ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("操作被中断", ex);
        } catch (Exception ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            if (cause instanceof IOException ioEx) {
                throw ioEx;
            }
            throw new IOException(cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage(), cause);
        }
    }

    private static String str(Object obj) {
        return obj == null ? "" : String.valueOf(obj);
    }

    private static String formatDuration(long durationMs) {
        long totalSec = durationMs / 1000L;
        long min = totalSec / 60L;
        long sec = totalSec % 60L;
        return String.format("%02d:%02d", min, sec);
    }

    private static final String BOOTSTRAP_JS = """
            (function() {
              const EVENT_NAMES = {
                inited: 'inited',
                request: 'request',
                updateAlert: 'updateAlert',
              };
              const listeners = {};
              const on = (eventName, handler) => {
                if (typeof handler === 'function') {
                  listeners[eventName] = handler;
                }
                return Promise.resolve();
              };
              const send = (eventName, data) => {
                if (eventName === EVENT_NAMES.inited) {
                  try {
                    const keys = data && data.sources ? Object.keys(data.sources).join(',') : '';
                    lx_host.inited(keys);
                  } catch (_) {}
                }
                return Promise.resolve();
              };
              // 轻量定时器垫片（QuickJS4J 默认无 setTimeout/clearTimeout）
              if (typeof globalThis.setTimeout !== 'function') {
                let __tid = 1;
                const __timers = new Set();
                globalThis.setTimeout = (fn, _ms, ...args) => {
                  const id = __tid++;
                  __timers.add(id);
                  Promise.resolve().then(() => {
                    if (__timers.delete(id) && typeof fn === 'function') fn(...args);
                  });
                  return id;
                };
                globalThis.clearTimeout = (id) => { __timers.delete(id); };
              }
              // 确保 crypto.getRandomValues 返回真实随机字节（防止 nonce 退化为全 0）
              if (typeof globalThis.crypto !== 'object' || globalThis.crypto === null) {
                globalThis.crypto = {};
              }
              globalThis.crypto.getRandomValues = (arr) => {
                if (!arr) return arr;
                const view = (typeof ArrayBuffer !== 'undefined' && ArrayBuffer.isView(arr))
                  ? new Uint8Array(arr.buffer, arr.byteOffset, arr.byteLength)
                  : arr;
                const len = view.length || 0;
                if (len <= 0) return arr;
                const hex = lx_host.randomHex(len);
                for (let i = 0; i < len; i++) {
                  view[i] = parseInt(hex.substr(i * 2, 2), 16) || 0;
                }
                return arr;
              };
              const request = (url, options, callback) => {
                const opts = typeof options === 'function' ? {} : (options || {});
                const cb = typeof options === 'function' ? options : callback;
                let cancelled = false;
                const reqHeaders = Object.assign({}, opts.headers || {});
                let reqBody = opts.body;
                if (reqBody === undefined && opts.json !== undefined && typeof opts.json === 'object') {
                  reqBody = opts.json;
                }
                if (reqBody === undefined && opts.form !== undefined) {
                  if (typeof opts.form === 'object' && opts.form !== null) {
                    reqBody = Object.keys(opts.form)
                      .map(k => encodeURIComponent(k) + '=' + encodeURIComponent(opts.form[k] == null ? '' : opts.form[k]))
                      .join('&');
                    if (!reqHeaders['Content-Type'] && !reqHeaders['content-type']) {
                      reqHeaders['Content-Type'] = 'application/x-www-form-urlencoded';
                    }
                  } else {
                    reqBody = String(opts.form);
                  }
                }
                const run = () => {
                  if (cancelled) return;
                  const isJsonCt = String(reqHeaders['Content-Type'] || reqHeaders['content-type'] || '')
                    .toLowerCase().includes('application/json');
                  const serializedBody = (reqBody && typeof reqBody === 'object' && reqBody.__lxBuf)
                    ? { __lxBuf: true, b64: reqBody.b64 }
                    : ((reqBody && typeof reqBody === 'object' && isJsonCt)
                      ? JSON.stringify(reqBody)
                      : (reqBody !== undefined ? reqBody : null));
                  const rawResp = lx_host.httpRequest(JSON.stringify({
                    url: String(url),
                    method: opts.method || 'GET',
                    headers: reqHeaders,
                    body: serializedBody,
                  }));
                  if (cancelled) return;
                  let parsed;
                  try {
                    parsed = JSON.parse(rawResp);
                  } catch (e) {
                    parsed = { error: 'Invalid HTTP bridge JSON', statusCode: 0, headers: {}, body: '' };
                  }
                  const rawText = parsed.body || '';
                  let body = rawText;
                  if (body && typeof body === 'string' && (body.trim().startsWith('{') || body.trim().startsWith('['))) {
                    try { body = JSON.parse(body); } catch (_) {}
                  }
                  const err = parsed.error ? new Error(parsed.error) : null;
                  const resp = {
                    statusCode: parsed.statusCode || 0,
                    statusMessage: '',
                    status: parsed.statusCode || 0,
                    headers: parsed.headers || {},
                    bytes: rawText.length,
                    raw: __makeBuf(lx_host.base64Encode(rawText)),
                    body,
                  };
                  if (typeof cb === 'function') {
                    // 对齐 ikun-music-desktop preload.js：第 3 个参数与 resp.body 一致（已解析 JSON）
                    cb(err, err ? null : resp, err ? null : body);
                  }
                };
                // 严格对齐 lx-music-desktop：先返回 cancel 函数，再异步回调 cb
                Promise.resolve().then(run);
                return () => { cancelled = true; };
              };
              const __b64ToBytes = (b64) => {
                const s = lx_host.base64DecodeLatin1(String(b64 || ''));
                const arr = new Uint8Array(s.length);
                for (let i = 0; i < s.length; i++) arr[i] = s.charCodeAt(i) & 0xff;
                return arr;
              };
              const __bytesToB64 = (bytes) => {
                let s = '';
                for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i] & 0xff);
                return lx_host.base64EncodeLatin1(s);
              };
              const __makeBuf = (b64) => {
                const arr = __b64ToBytes(b64);
                Object.defineProperty(arr, '__lxBuf', { value: true, enumerable: false });
                Object.defineProperty(arr, 'b64', { get() { return __bytesToB64(this); }, enumerable: false });
                Object.defineProperty(arr, 'toString', {
                  value: function(enc) {
                    return utils.buffer.bufToString(this, enc || 'utf8');
                  },
                  enumerable: false,
                });
                Object.defineProperty(arr, 'subarray', {
                  value: function(start, end) {
                    return __makeBuf(__bytesToB64(Uint8Array.prototype.subarray.call(this, start, end)));
                  },
                  enumerable: false,
                });
                Object.defineProperty(arr, 'slice', {
                  value: function(start, end) {
                    return __makeBuf(__bytesToB64(Uint8Array.prototype.slice.call(this, start, end)));
                  },
                  enumerable: false,
                });
                return arr;
              };
              const __toB64 = (input, enc) => {
                if (input && typeof input === 'object' && input.__lxBuf) return __bytesToB64(input);
                if (Array.isArray(input) || (typeof ArrayBuffer !== 'undefined' && ArrayBuffer.isView(input))) {
                  const bytes = Array.isArray(input)
                    ? input
                    : new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
                  return __bytesToB64(bytes);
                }
                const e = String(enc || 'utf8').toLowerCase();
                const str = String(input == null ? '' : input);
                if (e === 'base64') return str;
                if (e === 'hex') return lx_host.base64EncodeFromHex(str);
                if (e === 'latin1' || e === 'binary') return lx_host.base64EncodeLatin1(str);
                return lx_host.base64Encode(str);
              };
              const utils = {
                buffer: {
                  from: (data, enc) => __makeBuf(__toB64(data, enc)),
                  bufToString: (buf, enc) => {
                    const b64 = __toB64(buf, 'base64');
                    const e = String(enc || 'utf8').toLowerCase();
                    if (e === 'base64') return b64;
                    if (e === 'hex') return lx_host.hexEncodeFromBase64(b64);
                    if (e === 'latin1' || e === 'binary') return lx_host.base64DecodeLatin1(b64);
                    return lx_host.base64Decode(b64);
                  },
                },
                crypto: {
                  md5: (str) => lx_host.md5(String(str)),
                  randomBytes: (size) => {
                    const hex = lx_host.randomHex(Number(size) || 16);
                    return __makeBuf(lx_host.base64EncodeFromHex(hex));
                  },
                  aesEncrypt: (buffer, mode, key, iv) => {
                    const outB64 = lx_host.aesEncrypt(JSON.stringify({
                      data: __toB64(buffer, 'utf8'),
                      mode: String(mode || 'aes-128-cbc'),
                      key: __toB64(key, 'utf8'),
                      iv: iv != null ? __toB64(iv, 'utf8') : '',
                    }));
                    return __makeBuf(outB64);
                  },
                  rsaEncrypt: (buffer, key) => {
                    const outB64 = lx_host.rsaEncrypt(JSON.stringify({
                      data: __toB64(buffer, 'utf8'),
                      key: String(key || ''),
                    }));
                    return __makeBuf(outB64);
                  },
                },
                zlib: {
                  inflate: (buf) => {
                    try {
                      return Promise.resolve(__makeBuf(lx_host.zlibInflate(__toB64(buf, 'base64'))));
                    } catch (e) {
                      return Promise.reject(e);
                    }
                  },
                  deflate: (data) => {
                    try {
                      return Promise.resolve(__makeBuf(lx_host.zlibDeflate(__toB64(data, 'utf8'))));
                    } catch (e) {
                      return Promise.reject(e);
                    }
                  },
                },
              };
              let scriptInfo = { name: '', version: '1.0.0', description: '' };
              try { scriptInfo = JSON.parse(lx_host.scriptMeta()); } catch (_) {}
              globalThis.console = {
                log: () => {},
                info: () => {},
                warn: () => {},
                error: () => {},
                debug: () => {},
              };
              globalThis.module = { exports: {} };
              globalThis.exports = globalThis.module.exports;
              const __lxDoHttp = (url, opts) => {
                const rawResp = lx_host.httpRequest(JSON.stringify({
                  url: String(url),
                  method: (opts && opts.method) || 'GET',
                  headers: (opts && opts.headers) || {},
                  body: opts && opts.data !== undefined ? opts.data
                    : (opts && opts.body !== undefined ? opts.body
                    : (opts && opts.form !== undefined ? opts.form : null)),
                }));
                let parsed;
                try {
                  parsed = JSON.parse(rawResp);
                } catch (e) {
                  parsed = { error: 'Invalid HTTP bridge JSON', statusCode: 0, headers: {}, body: '' };
                }
                let body = parsed.body || '';
                if (body && typeof body === 'string' && (body.trim().startsWith('{') || body.trim().startsWith('['))) {
                  try { body = JSON.parse(body); } catch (_) {}
                }
                return { parsed, body };
              };
              const __axios = (cfgOrUrl, maybeCfg) => {
                const cfg = typeof cfgOrUrl === 'string'
                  ? Object.assign({ url: cfgOrUrl }, maybeCfg || {})
                  : (cfgOrUrl || {});
                let targetUrl = String(cfg.url || '');
                if (cfg.params && typeof cfg.params === 'object') {
                  const qs = Object.keys(cfg.params)
                    .map(k => encodeURIComponent(k) + '=' + encodeURIComponent(cfg.params[k] == null ? '' : cfg.params[k]))
                    .join('&');
                  if (qs) targetUrl += (targetUrl.includes('?') ? '&' : '?') + qs;
                }
                const { parsed, body } = __lxDoHttp(targetUrl, cfg);
                if (parsed.error) return Promise.reject(new Error(parsed.error));
                return Promise.resolve({
                  status: parsed.statusCode || 0,
                  statusCode: parsed.statusCode || 0,
                  headers: parsed.headers || {},
                  data: body,
                });
              };
              __axios.get = (url, cfg) => __axios(url, Object.assign({ method: 'GET' }, cfg || {}));
              __axios.post = (url, data, cfg) => __axios(url, Object.assign({ method: 'POST', data }, cfg || {}));
              __axios.put = (url, data, cfg) => __axios(url, Object.assign({ method: 'PUT', data }, cfg || {}));
              __axios.request = (cfg) => __axios(cfg);
              __axios.create = () => __axios;
              __axios.default = __axios;
              globalThis.require = (modName) => {
                const name = String(modName || '');
                if (name === 'axios' || name.includes('axios')) return __axios;
                if (name === 'crypto-js' || name === 'crypto') {
                  return {
                    MD5: (s) => ({ toString: () => lx_host.md5(String(s)) }),
                    createHash: () => {
                      let buf = '';
                      const h = {
                        update: (x) => { buf += String(x); return h; },
                        digest: () => lx_host.md5(buf),
                      };
                      return h;
                    },
                  };
                }
                return {};
              };
              globalThis.lx = {
                EVENT_NAMES,
                version: '2.0.0',
                env: 'desktop',
                currentScriptInfo: scriptInfo,
                on,
                send,
                request,
                utils,
              };
              globalThis.__lxDispatch = (payloadJson) => {
                const payload = JSON.parse(payloadJson);
                const finishOk = (val) => {
                  const url = typeof val === 'string' ? val : (val && typeof val.url === 'string' ? val.url : '');
                  if (url && url.length > 0) {
                    lx_host.complete(JSON.stringify({ reqId: payload.reqId, ok: true, value: url }));
                  } else {
                    lx_host.complete(JSON.stringify({ reqId: payload.reqId, ok: false, value: '脚本未返回有效音频直链' }));
                  }
                };
                const finishErr = (err) => {
                  lx_host.complete(JSON.stringify({
                    reqId: payload.reqId,
                    ok: false,
                    value: err && err.message ? err.message : String(err),
                  }));
                };
                const handler = listeners[EVENT_NAMES.request];
                if (handler) {
                  Promise.resolve()
                    .then(() => handler({
                      source: payload.source,
                      action: payload.action,
                      info: payload.info,
                    }))
                    .then(finishOk)
                    .catch(finishErr);
                  return;
                }
                // 兼容 MusicFree CommonJS 插件（module.exports.getMediaSource）
                const mf = globalThis.module && globalThis.module.exports;
                if (mf && typeof mf.getMediaSource === 'function') {
                  const info = (payload.info && payload.info.musicInfo) || {};
                  const quality = (payload.info && payload.info.type) || 'standard';
                  const mfQuality = quality === 'flac' ? 'lossless' : (quality === '320k' ? 'high' : 'standard');
                  Promise.resolve()
                    .then(() => mf.getMediaSource({
                      id: info.id,
                      songmid: info.songmid,
                      hash: info.hash,
                      title: info.name,
                      artist: info.singer,
                      album: info.albumName,
                    }, mfQuality))
                    .then(finishOk)
                    .catch(finishErr);
                  return;
                }
                // 兼容 BakaMusic v2 插件（module.exports = { manifest, handlers } -> handlers.media.resolve）
                if (mf && mf.handlers && mf.handlers.media && typeof mf.handlers.media.resolve === 'function') {
                  const info = (payload.info && payload.info.musicInfo) || {};
                  const quality = (payload.info && payload.info.type) || '320k';
                  const v2Quality = quality === 'flac' ? 'flac' : (quality === '320k' ? '320k' : '128k');
                  const storage = new Map();
                  const sdk = {
                    http: {
                      request: (req) => {
                        const r = req || {};
                        let targetUrl = String(r.url || '');
                        if (r.params && typeof r.params === 'object') {
                          const qs = Object.keys(r.params)
                            .map(k => encodeURIComponent(k) + '=' + encodeURIComponent(r.params[k] == null ? '' : r.params[k]))
                            .join('&');
                          if (qs) targetUrl += (targetUrl.includes('?') ? '&' : '?') + qs;
                        }
                        const { parsed, body } = __lxDoHttp(targetUrl, r);
                        if (parsed.error) return Promise.reject(new Error(parsed.error));
                        const rawText = typeof parsed.body === 'string' ? parsed.body : JSON.stringify(body);
                        return Promise.resolve({
                          status: parsed.statusCode || 0,
                          statusCode: parsed.statusCode || 0,
                          ok: (parsed.statusCode || 0) >= 200 && (parsed.statusCode || 0) < 300,
                          headers: parsed.headers || {},
                          body: body,
                          data: body,
                          text: () => rawText,
                          json: () => (typeof body === 'string' ? JSON.parse(body) : body),
                        });
                      },
                    },
                    bytes: {
                      encode: (str, enc) => {
                        const e = String(enc || 'utf8').toLowerCase();
                        return e === 'base64' ? lx_host.base64Decode(String(str)) : String(str);
                      },
                      decode: (data, enc) => {
                        const e = String(enc || 'utf8').toLowerCase();
                        return e === 'base64' ? lx_host.base64Encode(String(data)) : String(data);
                      },
                    },
                    crypto: {
                      hash: (alg, data) => lx_host.md5(String(data)),
                      randomBytes: (size) => lx_host.randomHex(Number(size) || 16),
                    },
                    storage: {
                      get: (k) => (storage.has(k) ? storage.get(k) : null),
                      set: (k, v) => { storage.set(k, v); },
                      remove: (k) => { storage.delete(k); },
                    },
                    settings: {},
                    log: { info: () => {}, error: () => {}, warn: () => {} },
                  };
                  const entity = {
                    id: String(info.id || info.songmid || info.hash || ''),
                    songmid: String(info.songmid || info.id || ''),
                    hash: String(info.hash || info.id || ''),
                    title: String(info.name || ''),
                    name: String(info.name || ''),
                    artists: info.singer ? String(info.singer).split(/\\s*\\/\\s*/).map(n => ({ name: n })) : [],
                    album: info.albumName ? { name: String(info.albumName), id: String(info.albumId || '') } : undefined,
                    artwork: '',
                    mediaType: 'music',
                    qualities: {
                      low: {},
                      standard: {},
                      high: {},
                      super: {},
                      lossless: {},
                      '128k': {},
                      '320k': {},
                      flac: {},
                      flac24bit: {},
                    },
                    extra: {},
                  };
                  const prepared = typeof mf.handlers.media.prepare === 'function'
                    ? mf.handlers.media.prepare({ entity, quality: v2Quality })
                    : { sourceId: mf.manifest && mf.manifest.sourceId, id: entity.id, quality: v2Quality, raw: entity };
                  if (prepared && typeof prepared === 'object') {
                    if (!prepared.raw) prepared.raw = entity;
                    if (!prepared.entity) prepared.entity = entity;
                    if (!prepared.qualities) prepared.qualities = entity.qualities;
                  }
                  Promise.resolve()
                    .then(() => mf.handlers.media.resolve(prepared, sdk))
                    .then(finishOk)
                    .catch(finishErr);
                  return;
                }
                lx_host.complete(JSON.stringify({ reqId: payload.reqId, ok: false, value: '脚本未注册 request 监听器或 getMediaSource' }));
              };
            })();
            """;
}
