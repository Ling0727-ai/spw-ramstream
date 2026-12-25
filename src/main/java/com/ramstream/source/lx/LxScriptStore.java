package com.ramstream.source.lx;

import com.ramstream.common.json.MiniJson;
import com.ramstream.source.lx.LxScriptData.LxScriptEntry;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * LX 自定义音源脚本持久化存储（~/.spw-ramstream/lx-scripts/ + lx-sources.json）。
 * 支持本地 .js 文件导入与 http(s):// 订阅链接在线拉取导入。
 */
public final class LxScriptStore {

    private static final String INDEX_FILE = "lx-sources.json";
    private static final String SCRIPTS_DIR = "lx-scripts";

    private final Path dataDir;
    private final Path indexPath;
    private final Path scriptsDir;

    public LxScriptStore(Path dataDir) {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir must not be null");
        this.indexPath = dataDir.resolve(INDEX_FILE);
        this.scriptsDir = dataDir.resolve(SCRIPTS_DIR);
    }

    public synchronized LxScriptEntry importFromPathOrUrl(String pathOrUrl, OkHttpClient httpClient)
            throws IOException {
        Objects.requireNonNull(pathOrUrl, "pathOrUrl must not be null");
        String trimmed = pathOrUrl.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("路径或订阅链接不能为空");
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return importFromUrl(trimmed, httpClient);
        }
        return importScript(Path.of(trimmed));
    }

    public synchronized LxScriptEntry importFromUrl(String subscriptionUrl, OkHttpClient httpClient)
            throws IOException {
        Objects.requireNonNull(httpClient, "httpClient must not be null");
        URI uri = URI.create(subscriptionUrl.trim());
        Request request = new Request.Builder()
                .url(uri.toString())
                .header("User-Agent", "spw-ramstream/0.1.0")
                .get()
                .build();
        String content;
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("下载 LX 音源订阅失败: HTTP " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("音源订阅响应为空");
            }
            content = body.string();
        }
        if (content.isBlank()) {
            throw new IOException("音源订阅内容为空");
        }
        String rawPath = uri.getPath();
        String fallbackName = rawPath != null && rawPath.contains("/")
                ? rawPath.substring(rawPath.lastIndexOf('/') + 1)
                : "lx-source.js";
        if (fallbackName.isBlank()) {
            fallbackName = "lx-source.js";
        }
        return persistScript(fallbackName, content, subscriptionUrl.trim());
    }

    public synchronized LxScriptEntry importScript(Path sourceFile) throws IOException {
        Objects.requireNonNull(sourceFile, "sourceFile must not be null");
        if (!Files.isRegularFile(sourceFile)) {
            throw new IOException("找不到音源脚本文件: " + sourceFile);
        }
        String content = Files.readString(sourceFile, StandardCharsets.UTF_8);
        return persistScript(sourceFile.getFileName().toString(), content, "");
    }

    private LxScriptEntry persistScript(String fallbackName, String content, String sourceUrl) throws IOException {
        String id = "lx-" + UUID.randomUUID().toString().substring(0, 8);
        Files.createDirectories(scriptsDir);
        String storedName = id + ".js";
        Files.writeString(scriptsDir.resolve(storedName), content, StandardCharsets.UTF_8);

        LxScriptEntry parsed = LxScriptData.parseMetadata(id, fallbackName, content, sourceUrl);
        LxScriptEntry stored = new LxScriptEntry(
                id, parsed.name(), parsed.version(), parsed.description(), storedName, sourceUrl);

        List<LxScriptEntry> all = loadAll();
        all.add(stored);
        saveAll(all);
        return stored;
    }

    public synchronized List<LxScriptEntry> loadAll() throws IOException {
        if (!Files.isRegularFile(indexPath)) {
            return new ArrayList<>();
        }
        String raw = Files.readString(indexPath, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return new ArrayList<>();
        }
        Map<String, Object> root = MiniJson.parseObject(raw);
        Object listObj = root.get("scripts");
        if (!(listObj instanceof List<?> list)) {
            return new ArrayList<>();
        }
        List<LxScriptEntry> result = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                result.add(new LxScriptEntry(
                        str(map, "id"),
                        str(map, "name"),
                        str(map, "version"),
                        str(map, "description"),
                        str(map, "storedFileName"),
                        str(map, "sourceUrl")));
            }
        }
        return result;
    }

    public synchronized String readScriptContent(LxScriptEntry entry) throws IOException {
        Path path = scriptsDir.resolve(entry.storedFileName());
        if (!Files.isRegularFile(path)) {
            throw new IOException("脚本文件已丢失: " + path.getFileName());
        }
        return Files.readString(path, StandardCharsets.UTF_8);
    }

    public synchronized boolean deleteById(String id) throws IOException {
        List<LxScriptEntry> all = loadAll();
        LxScriptEntry removed = null;
        for (LxScriptEntry entry : all) {
            if (entry.id().equals(id)) {
                removed = entry;
                break;
            }
        }
        if (removed == null) {
            return false;
        }
        all.remove(removed);
        saveAll(all);
        Files.deleteIfExists(scriptsDir.resolve(removed.storedFileName()));
        return true;
    }

    private void saveAll(List<LxScriptEntry> scripts) throws IOException {
        Files.createDirectories(dataDir);
        List<Map<String, Object>> serialized = new ArrayList<>(scripts.size());
        for (LxScriptEntry entry : scripts) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", entry.id());
            map.put("name", entry.name());
            map.put("version", entry.version());
            map.put("description", entry.description());
            map.put("storedFileName", entry.storedFileName());
            map.put("sourceUrl", entry.sourceUrl());
            serialized.add(map);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("scripts", serialized);
        Files.writeString(indexPath, MiniJson.stringifyPretty(root), StandardCharsets.UTF_8);
    }

    private static String str(Map<?, ?> map, String key) {
        Object val = map.get(key);
        return val == null ? "" : String.valueOf(val);
    }
}
