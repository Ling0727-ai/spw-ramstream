package com.ramstream.source.online;

import com.ramstream.common.json.MiniJson;
import com.ramstream.common.tls.TlsContextFactory;
import com.ramstream.common.tls.TlsContextFactory.TlsClientConfig;
import com.ramstream.common.tls.TlsPolicy;
import com.ramstream.source.online.OnlineTrackData.OnlinePlatform;
import com.ramstream.source.online.OnlineTrackData.OnlineTrack;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 网易云 (wy) / QQ 音乐 (tx) / 酷狗 (kg) 搜索客户端。
 * 仅负责返回标准化曲目元信息；播放直链交由用户导入的 LX 自定义音源脚本解析。
 */
public final class OnlineSearchClient {

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    private final OkHttpClient client;

    public OnlineSearchClient(OkHttpClient client) {
        this.client = Objects.requireNonNull(client, "client must not be null");
    }

    public static OnlineSearchClient createDefault() throws IOException {
        TlsClientConfig tls;
        try {
            tls = TlsContextFactory.create(new TlsPolicy.InsecureAllowSelfSigned());
        } catch (GeneralSecurityException ex) {
            throw new IOException("Failed to create TLS context for OnlineSearchClient", ex);
        }
        OkHttpClient http = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(10))
                .readTimeout(Duration.ofSeconds(15))
                .sslSocketFactory(tls.sslContext().getSocketFactory(), tls.trustManager())
                .hostnameVerifier(tls.hostnameVerifier())
                .build();
        return new OnlineSearchClient(http);
    }

    public OkHttpClient httpClient() {
        return client;
    }

    public List<OnlineTrack> searchAll(String keyword, int limitPerPlatform) {
        List<OnlineTrack> merged = new ArrayList<>();
        for (OnlinePlatform platform : OnlinePlatform.values()) {
            try {
                merged.addAll(search(platform, keyword, limitPerPlatform));
            } catch (IOException | RuntimeException ignored) {
                // 单平台搜索失败不影响其余平台结果
            }
        }
        return merged;
    }

    public List<OnlineTrack> search(OnlinePlatform platform, String keyword, int limit) throws IOException {
        Objects.requireNonNull(platform, "platform must not be null");
        if (keyword == null || keyword.isBlank()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 50));
        String encoded = URLEncoder.encode(keyword.trim(), StandardCharsets.UTF_8);
        return switch (platform) {
            case WY -> searchNetEase(encoded, safeLimit);
            case TX -> searchQq(encoded, safeLimit);
            case KG -> searchKugou(encoded, safeLimit);
        };
    }

    private List<OnlineTrack> searchNetEase(String encodedKeyword, int limit) throws IOException {
        String url = "https://music.163.com/api/search/get/web?type=1&offset=0&limit=" + limit + "&s=" + encodedKeyword;
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://music.163.com/")
                .get()
                .build();
        String json = executeText(req);
        Map<String, Object> root = MiniJson.parseObject(json);
        Map<String, Object> result = asMap(root.get("result"));
        List<Object> songs = asList(result.get("songs"));

        List<OnlineTrack> tracks = new ArrayList<>(songs.size());
        for (Object item : songs) {
            Map<String, Object> song = asMap(item);
            String id = str(song.get("id"));
            if (id.isEmpty()) {
                continue;
            }
            String title = str(song.get("name"));
            List<Object> artists = asList(song.get("artists"));
            String artist = artists.stream()
                    .map(OnlineSearchClient::asMap)
                    .map(a -> str(a.get("name")))
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.joining(" / "));
            Map<String, Object> albumObj = asMap(song.get("album"));
            String album = str(albumObj.get("name"));
            long durationMs = longVal(song.get("duration"));
            tracks.add(new OnlineTrack(OnlinePlatform.WY, id, title, artist, album, durationMs, "", ""));
        }
        return tracks;
    }

    private List<OnlineTrack> searchQq(String encodedKeyword, int limit) throws IOException {
        String url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?ct=24&qqmusic_ver=1298&new_json=1"
                + "&remoteplace=txt.yqq.song&t=0&aggr=1&cr=1&catZhida=1&lossless=0&flag_qc=0&p=1&n=" + limit
                + "&w=" + encodedKeyword + "&format=json";
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://y.qq.com/")
                .get()
                .build();
        String json = executeText(req);
        Map<String, Object> root = MiniJson.parseObject(json);
        Map<String, Object> data = asMap(root.get("data"));
        Map<String, Object> songObj = asMap(data.get("song"));
        List<Object> list = asList(songObj.get("list"));

        List<OnlineTrack> tracks = new ArrayList<>(list.size());
        for (Object item : list) {
            Map<String, Object> song = asMap(item);
            String mid = str(song.get("mid"));
            if (mid.isEmpty()) {
                mid = str(song.get("songmid"));
            }
            if (mid.isEmpty()) {
                continue;
            }
            String title = firstNonBlank(str(song.get("title")), str(song.get("songname")));
            List<Object> singers = asList(song.get("singer"));
            String artist = singers.stream()
                    .map(OnlineSearchClient::asMap)
                    .map(s -> str(s.get("name")))
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.joining(" / "));
            Map<String, Object> albumObj = asMap(song.get("album"));
            String album = firstNonBlank(str(albumObj.get("name")), str(song.get("albumname")));
            String albumMid = firstNonBlank(str(albumObj.get("mid")), str(song.get("albummid")));
            String picUrl = albumMid.isEmpty()
                    ? ""
                    : "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + albumMid + ".jpg";
            long durationSec = longVal(song.get("interval"));
            tracks.add(new OnlineTrack(OnlinePlatform.TX, mid, title, artist, album, durationSec * 1000L, picUrl, ""));
        }
        return tracks;
    }

    private List<OnlineTrack> searchKugou(String encodedKeyword, int limit) throws IOException {
        String url = "https://songsearch.kugou.com/song_search_v2?keyword=" + encodedKeyword
                + "&page=1&pagesize=" + limit + "&platform=WebFilter&format=json";
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://www.kugou.com/")
                .get()
                .build();
        String json = executeText(req);
        Map<String, Object> root = MiniJson.parseObject(json);
        Map<String, Object> data = asMap(root.get("data"));
        List<Object> lists = asList(data.get("lists"));

        List<OnlineTrack> tracks = new ArrayList<>(lists.size());
        for (Object item : lists) {
            Map<String, Object> song = asMap(item);
            String hash = firstNonBlank(str(song.get("FileHash")), str(song.get("Hash")));
            if (hash.isEmpty()) {
                continue;
            }
            String title = stripEm(firstNonBlank(str(song.get("SongName")), str(song.get("OriSongName"))));
            String artist = stripEm(str(song.get("SingerName")));
            String album = stripEm(str(song.get("AlbumName")));
            long durationSec = longVal(song.get("Duration"));
            String albumId = str(song.get("AlbumID"));
            tracks.add(new OnlineTrack(OnlinePlatform.KG, hash, title, artist, album, durationSec * 1000L, "", albumId));
        }
        return tracks;
    }

    private String executeText(Request request) throws IOException {
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("Online search failed with HTTP " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("Empty search response body");
            }
            return body.string();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object obj) {
        return obj instanceof List<?> list ? (List<Object>) list : List.of();
    }

    private static String str(Object obj) {
        return obj == null ? "" : String.valueOf(obj).trim();
    }

    private static long longVal(Object obj) {
        if (obj instanceof Number n) {
            return n.longValue();
        }
        if (obj instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static String firstNonBlank(String a, String b) {
        return !a.isBlank() ? a : b;
    }

    private static String stripEm(String s) {
        return s.replace("<em>", "").replace("</em>", "").trim();
    }
}
