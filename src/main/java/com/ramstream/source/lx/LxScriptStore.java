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
        List<LxScriptEntry> imported = importAllFromPathOrUrl(pathOrUrl, httpClient);
        return imported.get(0);
    }

    /**
     * 支持导入单个本地 .js、单个远程 .js 链接，或 {"plugins": [{name, version, url}, ...]} 订阅清单 JSON。
     */
    public synchronized List<LxScriptEntry> importAllFromPathOrUrl(String pathOrUrl, OkHttpClient httpClient)
            throws IOException {
        Objects.requireNonNull(pathOrUrl, "pathOrUrl must not be null");
        String trimmed = pathOrUrl.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("路径或订阅链接不能为空");
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return importAllFromUrl(trimmed, httpClient);
        }
        return List.of(importScript(Path.of(trimmed)));
    }

    public synchronized LxScriptEntry importFromUrl(String subscriptionUrl, OkHttpClient httpClient)
            throws IOException {
        return importAllFromUrl(subscriptionUrl, httpClient).get(0);
    }

    public synchronized List<LxScriptEntry> importAllFromUrl(String subscriptionUrl, OkHttpClient httpClient)
            throws IOException {
        Objects.requireNonNull(httpClient, "httpClient must not be null");
        URI uri = URI.create(subscriptionUrl.trim());
        String content = fetchText(uri, httpClient);
        if (content.isBlank()) {
            throw new IOException("音源订阅内容为空");
        }

        // 若返回的是 {"plugins": [...]} 订阅清单 JSON，自动展开下载其中的 .js 音源
        String stripped = content.trim();
        if (stripped.startsWith("{") && stripped.contains("\"plugins\"")) {
            List<LxScriptEntry> expanded = importSubscriptionManifest(stripped, uri, httpClient);
            if (!expanded.isEmpty()) {
                return expanded;
            }
        }

        String rawPath = uri.getPath();
        String fallbackName = rawPath != null && rawPath.contains("/")
                ? rawPath.substring(rawPath.lastIndexOf('/') + 1)
                : "lx-source.js";
        if (fallbackName.isBlank()) {
            fallbackName = "lx-source.js";
        }
        return List.of(persistScript(fallbackName, content, subscriptionUrl.trim()));
    }

    private List<LxScriptEntry> importSubscriptionManifest(
            String json, URI manifestUri, OkHttpClient httpClient) throws IOException {
        Map<String, Object> root = MiniJson.parseObject(json);
        Object pluginsObj = root.get("plugins");
        if (!(pluginsObj instanceof List<?> plugins) || plugins.isEmpty()) {
            throw new IOException("订阅清单 JSON 中未包含任何 plugins");
        }
        List<LxScriptEntry> imported = new ArrayList<>();
        for (Object item : plugins) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            String pluginUrl = str(map, "url").trim();
            if (pluginUrl.isEmpty()) {
                continue;
            }
            String pluginName = str(map, "name").trim();
            String pluginVersion = str(map, "version").trim();
            String pluginAuthor = str(map, "author").trim();
            URI resolvedUri = manifestUri.resolve(pluginUrl);
            try {
                String scriptText = fetchText(resolvedUri, httpClient);
                if (scriptText.isBlank()) {
                    continue;
                }
                String displayName = pluginName.isEmpty() ? resolvedUri.getPath() : pluginName;
                LxScriptEntry entry = persistScriptWithMeta(
                        displayName,
                        pluginVersion.isEmpty() ? "1.0.0" : pluginVersion,
                        pluginAuthor.isEmpty() ? "" : "Author: " + pluginAuthor,
                        scriptText,
                        resolvedUri.toString());
                imported.add(entry);
            } catch (IOException ignored) {
                // 单个插件下载失败不阻塞其余插件导入
            }
        }
        if (imported.isEmpty()) {
            throw new IOException("订阅清单中的插件全部下载失败");
        }
        return imported;
    }

    private String fetchText(URI uri, OkHttpClient httpClient) throws IOException {
        Request request = new Request.Builder()
                .url(uri.toString())
                .header("User-Agent", "spw-ramstream/0.1.0")
                .get()
                .build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("下载音源失败: HTTP " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("音源响应为空");
            }
            return body.string();
        }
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
        LxScriptEntry parsed = LxScriptData.parseMetadata("tmp", fallbackName, content, sourceUrl);
        return persistScriptWithMeta(parsed.name(), parsed.version(), parsed.description(), content, sourceUrl);
    }

    private LxScriptEntry persistScriptWithMeta(
            String name, String version, String description, String content, String sourceUrl) throws IOException {
        Files.createDirectories(scriptsDir);
        List<LxScriptEntry> all = loadAll();

        // 按订阅链接（优先）或名称去重，避免重复导入产生多份相同音源
        int existingIdx = -1;
        for (int i = 0; i < all.size(); i++) {
            LxScriptEntry cur = all.get(i);
            boolean sameUrl = sourceUrl != null && !sourceUrl.isBlank() && sourceUrl.equals(cur.sourceUrl());
            boolean sameLocalName = (sourceUrl == null || sourceUrl.isBlank())
                    && (cur.sourceUrl() == null || cur.sourceUrl().isBlank())
                    && name.equals(cur.name());
            if (sameUrl || sameLocalName) {
                existingIdx = i;
                break;
            }
        }

        String id = existingIdx >= 0
                ? all.get(existingIdx).id()
                : "lx-" + UUID.randomUUID().toString().substring(0, 8);
        String storedName = existingIdx >= 0 ? all.get(existingIdx).storedFileName() : id + ".js";
        Files.writeString(scriptsDir.resolve(storedName), content, StandardCharsets.UTF_8);

        LxScriptEntry stored = new LxScriptEntry(id, name, version, description, storedName, sourceUrl);
        if (existingIdx >= 0) {
            all.set(existingIdx, stored);
        } else {
            all.add(stored);
        }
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
