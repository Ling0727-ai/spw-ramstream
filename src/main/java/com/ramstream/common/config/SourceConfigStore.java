package com.ramstream.common.config;

import com.ramstream.common.json.MiniJson;
import com.ramstream.common.tls.TlsPolicy;
import com.ramstream.source.shared.RemoteSourceData.AuthConfig;
import com.ramstream.source.shared.RemoteSourceData.RemoteSourceConfig;
import com.ramstream.source.smb.SmbSourceConfig;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 本地 sources.json 配置持久化存储（供本机 Web 管理 UI 与远程客户端复用）。
 */
public final class SourceConfigStore {

    public static final String FILE_NAME = "sources.json";

    private final Path filePath;

    public SourceConfigStore(Path dataDirectory) {
        Objects.requireNonNull(dataDirectory, "dataDirectory must not be null");
        this.filePath = dataDirectory.resolve(FILE_NAME);
    }

    public Path filePath() {
        return filePath;
    }

    public record StoredSource(
            String id,
            String name,
            String type,
            String url,
            String host,
            int port,
            String share,
            String domain,
            String username,
            String password,
            String tlsPolicy,
            String caPemPath,
            String certPinSha256) {

        public StoredSource {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("id must not be blank");
            }
            type = type == null ? "" : type.trim().toLowerCase(Locale.ROOT);
            if (!"webdav".equals(type) && !"smb".equals(type)) {
                throw new IllegalArgumentException("Unsupported source type: " + type);
            }
            name = name == null || name.isBlank() ? id : name.trim();
            url = url == null ? "" : url.trim();
            host = host == null ? "" : host.trim();
            port = port <= 0 ? ("smb".equals(type) ? SmbSourceConfig.DEFAULT_PORT : 443) : port;
            share = share == null ? "" : share.trim();
            domain = domain == null ? "" : domain.trim();
            username = username == null ? "" : username;
            password = password == null ? "" : password;
            tlsPolicy = tlsPolicy == null || tlsPolicy.isBlank() ? "insecure" : tlsPolicy.trim().toLowerCase(Locale.ROOT);
            caPemPath = caPemPath == null ? "" : caPemPath.trim();
            certPinSha256 = certPinSha256 == null ? "" : certPinSha256.trim();

            if ("webdav".equals(type) && url.isEmpty()) {
                throw new IllegalArgumentException("WebDAV source requires url");
            }
            if ("smb".equals(type) && (host.isEmpty() || share.isEmpty())) {
                throw new IllegalArgumentException("SMB source requires host and share");
            }
        }

        public RemoteSourceConfig toWebDavConfig() {
            if (!"webdav".equals(type)) {
                throw new IllegalStateException("Source is not WebDAV: " + id);
            }
            AuthConfig auth = username.isEmpty() ? AuthConfig.none() : new AuthConfig.Basic(username, password);
            TlsPolicy policy = switch (tlsPolicy) {
                case "strict" -> TlsPolicy.strict();
                case "custom_ca" -> new TlsPolicy.CustomCa(Path.of(caPemPath));
                case "cert_pin" -> new TlsPolicy.CertPin(certPinSha256);
                default -> new TlsPolicy.InsecureAllowSelfSigned();
            };
            return new RemoteSourceConfig(
                    id,
                    URI.create(url),
                    auth,
                    policy,
                    RemoteSourceConfig.DEFAULT_CONNECT_TIMEOUT,
                    RemoteSourceConfig.DEFAULT_READ_TIMEOUT);
        }

        public SmbSourceConfig toSmbConfig() {
            if (!"smb".equals(type)) {
                throw new IllegalStateException("Source is not SMB: " + id);
            }
            return new SmbSourceConfig(id, host, port, share, domain, username, password);
        }

        /**
         * 返回脱敏后的 Map，绝不向 Web UI 或日志暴露明文密码。
         */
        public Map<String, Object> toPublicMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", id);
            map.put("name", name);
            map.put("type", type);
            map.put("url", url);
            map.put("host", host);
            map.put("port", port);
            map.put("share", share);
            map.put("domain", domain);
            map.put("username", username);
            map.put("hasPassword", !password.isEmpty());
            map.put("tlsPolicy", tlsPolicy);
            map.put("caPemPath", caPemPath);
            map.put("certPinSha256", certPinSha256);
            return map;
        }
    }

    public synchronized List<StoredSource> loadAll() throws IOException {
        if (!Files.isRegularFile(filePath)) {
            return new ArrayList<>();
        }
        String raw = Files.readString(filePath, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return new ArrayList<>();
        }
        Map<String, Object> root = MiniJson.parseObject(raw);
        Object listObj = root.get("sources");
        if (!(listObj instanceof List<?> items)) {
            return new ArrayList<>();
        }
        List<StoredSource> result = new ArrayList<>();
        for (Object item : items) {
            if (item instanceof Map<?, ?> rawMap) {
                result.add(fromMap(rawMap));
            }
        }
        return result;
    }

    public synchronized StoredSource upsert(StoredSource source) throws IOException {
        Objects.requireNonNull(source, "source must not be null");
        List<StoredSource> all = loadAll();
        boolean replaced = false;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).id().equals(source.id())) {
                StoredSource existing = all.get(i);
                // 若前端留空密码则保留原有密码
                StoredSource merged = source.password().isEmpty() && !existing.password().isEmpty()
                        ? new StoredSource(
                                source.id(),
                                source.name(),
                                source.type(),
                                source.url(),
                                source.host(),
                                source.port(),
                                source.share(),
                                source.domain(),
                                source.username(),
                                existing.password(),
                                source.tlsPolicy(),
                                source.caPemPath(),
                                source.certPinSha256())
                        : source;
                all.set(i, merged);
                source = merged;
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            all.add(source);
        }
        saveAll(all);
        return source;
    }

    public synchronized boolean deleteById(String id) throws IOException {
        List<StoredSource> all = loadAll();
        boolean removed = all.removeIf(s -> s.id().equals(id));
        if (removed) {
            saveAll(all);
        }
        return removed;
    }

    public synchronized StoredSource findById(String id) throws IOException {
        for (StoredSource s : loadAll()) {
            if (s.id().equals(id)) {
                return s;
            }
        }
        return null;
    }

    private void saveAll(List<StoredSource> sources) throws IOException {
        Files.createDirectories(filePath.getParent());
        List<Map<String, Object>> serialized = new ArrayList<>(sources.size());
        for (StoredSource s : sources) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", s.id());
            map.put("name", s.name());
            map.put("type", s.type());
            map.put("url", s.url());
            map.put("host", s.host());
            map.put("port", s.port());
            map.put("share", s.share());
            map.put("domain", s.domain());
            map.put("username", s.username());
            map.put("password", s.password());
            map.put("tls_policy", s.tlsPolicy());
            map.put("ca_pem_path", s.caPemPath());
            map.put("cert_pin_sha256", s.certPinSha256());
            serialized.add(map);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("sources", serialized);
        Files.writeString(filePath, MiniJson.stringifyPretty(root), StandardCharsets.UTF_8);
    }

    public static StoredSource fromMap(Map<?, ?> map) {
        return new StoredSource(
                str(map, "id"),
                str(map, "name"),
                str(map, "type"),
                str(map, "url"),
                str(map, "host"),
                intVal(map, "port", 0),
                str(map, "share"),
                str(map, "domain"),
                str(map, "username"),
                str(map, "password"),
                firstNonBlank(str(map, "tls_policy"), str(map, "tlsPolicy")),
                firstNonBlank(str(map, "ca_pem_path"), str(map, "caPemPath")),
                firstNonBlank(str(map, "cert_pin_sha256"), str(map, "certPinSha256")));
    }

    private static String str(Map<?, ?> map, String key) {
        Object val = map.get(key);
        return val == null ? "" : String.valueOf(val);
    }

    private static int intVal(Map<?, ?> map, String key, int defaultValue) {
        Object val = map.get(key);
        if (val instanceof Number n) {
            return n.intValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }
}
