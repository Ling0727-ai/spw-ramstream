package com.ramstream.source.online;

import com.ramstream.common.json.MiniJson;
import com.ramstream.source.online.OnlineTrackData.OnlinePlatform;
import com.ramstream.source.online.OnlineTrackData.OnlineTrack;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 网易云 (wy) / QQ 音乐 (tx) / 酷狗 (kg) 歌词与封面抓取客户端。
 * 所有网络错误均优雅降级为空歌词 / 空封面，不影响音频播放。
 */
public final class OnlineMetadataClient {

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static final int MAX_COVER_BYTES = 4 * 1024 * 1024;

    public record OnlineMetadata(String lyrics, byte[] coverBytes) {
        public static final OnlineMetadata EMPTY = new OnlineMetadata("", null);

        public OnlineMetadata {
            lyrics = lyrics == null ? "" : lyrics;
        }
    }

    private final OkHttpClient client;

    public OnlineMetadataClient(OkHttpClient client) {
        this.client = Objects.requireNonNull(client, "client must not be null");
    }

    public OnlineMetadata fetch(OnlineTrack track) {
        if (track == null) {
            return OnlineMetadata.EMPTY;
        }
        String lyrics = fetchLyrics(track);
        byte[] cover = fetchCover(track);
        return new OnlineMetadata(lyrics, cover);
    }

    public String fetchLyrics(OnlineTrack track) {
        if (track == null) {
            return "";
        }
        try {
            return switch (track.platform()) {
                case WY -> fetchNetEaseLyrics(track.songId());
                case TX -> fetchQqLyrics(track.songId());
                case KG -> fetchKugouLyrics(track.songId(), track.title());
            };
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    public byte[] fetchCover(OnlineTrack track) {
        if (track == null) {
            return null;
        }
        try {
            String picUrl = track.picUrl();
            if ((picUrl == null || picUrl.isBlank()) && track.platform() == OnlinePlatform.WY) {
                picUrl = fetchNetEaseCoverUrl(track.songId());
            }
            if (picUrl == null || picUrl.isBlank()) {
                return null;
            }
            return downloadBytes(picUrl);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private String fetchNetEaseLyrics(String songId) throws IOException {
        if (songId == null || songId.isBlank()) {
            return "";
        }
        String url = "https://music.163.com/api/song/lyric?id="
                + URLEncoder.encode(songId.trim(), StandardCharsets.UTF_8)
                + "&lv=-1&tv=-1";
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://music.163.com/")
                .get()
                .build();
        Map<String, Object> root = MiniJson.parseObject(executeText(req));
        Map<String, Object> lrc = asMap(root.get("lrc"));
        return str(lrc.get("lyric"));
    }

    private String fetchNetEaseCoverUrl(String songId) throws IOException {
        if (songId == null || songId.isBlank()) {
            return "";
        }
        String encodedIds = URLEncoder.encode("[" + songId.trim() + "]", StandardCharsets.UTF_8);
        String url = "https://music.163.com/api/song/detail/?ids=" + encodedIds;
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://music.163.com/")
                .get()
                .build();
        Map<String, Object> root = MiniJson.parseObject(executeText(req));
        List<Object> songs = asList(root.get("songs"));
        if (songs.isEmpty()) {
            return "";
        }
        Map<String, Object> album = asMap(asMap(songs.get(0)).get("album"));
        return str(album.get("picUrl"));
    }

    private String fetchQqLyrics(String songMid) throws IOException {
        if (songMid == null || songMid.isBlank()) {
            return "";
        }
        String url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid="
                + URLEncoder.encode(songMid.trim(), StandardCharsets.UTF_8)
                + "&format=json&nobase64=1";
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://y.qq.com/")
                .get()
                .build();
        String text = executeText(req).trim();
        Map<String, Object> root = MiniJson.parseObject(text);
        return decodeHtmlEntities(str(root.get("lyric")));
    }

    private String fetchKugouLyrics(String hash, String title) throws IOException {
        if (hash == null || hash.isBlank()) {
            return "";
        }
        String keyword = URLEncoder.encode(title == null ? "" : title.trim(), StandardCharsets.UTF_8);
        String searchUrl = "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword="
                + keyword
                + "&hash="
                + URLEncoder.encode(hash.trim(), StandardCharsets.UTF_8);
        Request searchReq = new Request.Builder()
                .url(searchUrl)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://www.kugou.com/")
                .get()
                .build();
        Map<String, Object> searchRoot = MiniJson.parseObject(executeText(searchReq));
        List<Object> candidates = asList(searchRoot.get("candidates"));
        if (candidates.isEmpty()) {
            return "";
        }
        Map<String, Object> first = asMap(candidates.get(0));
        String id = str(first.get("id"));
        String accesskey = str(first.get("accesskey"));
        if (id.isEmpty() || accesskey.isEmpty()) {
            return "";
        }
        String dlUrl = "https://krcs.kugou.com/download?ver=1&client=pc&id="
                + URLEncoder.encode(id, StandardCharsets.UTF_8)
                + "&accesskey="
                + URLEncoder.encode(accesskey, StandardCharsets.UTF_8)
                + "&fmt=lrc&charset=utf8";
        Request dlReq = new Request.Builder()
                .url(dlUrl)
                .header("User-Agent", USER_AGENT)
                .get()
                .build();
        Map<String, Object> dlRoot = MiniJson.parseObject(executeText(dlReq));
        String b64 = str(dlRoot.get("content"));
        if (b64.isEmpty()) {
            return "";
        }
        try {
            return new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private String executeText(Request request) throws IOException {
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("HTTP " + response.code());
            }
            ResponseBody body = response.body();
            return body == null ? "" : body.string();
        }
    }

    private byte[] downloadBytes(String url) throws IOException {
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .get()
                .build();
        try (Response response = client.newCall(req).execute()) {
            if (!response.isSuccessful()) {
                return null;
            }
            ResponseBody body = response.body();
            if (body == null) {
                return null;
            }
            long len = body.contentLength();
            if (len > MAX_COVER_BYTES) {
                return null;
            }
            byte[] bytes = body.bytes();
            return bytes.length == 0 || bytes.length > MAX_COVER_BYTES ? null : bytes;
        }
    }

    static String decodeHtmlEntities(String raw) {
        if (raw == null || raw.indexOf('&') < 0) {
            return raw == null ? "" : raw;
        }
        return raw.replace("&apos;", "'")
                .replace("&quot;", "\"")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&")
                .replace("&#39;", "'")
                .replace("&#10;", "\n")
                .replace("&#13;", "\r");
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
        return obj == null ? "" : String.valueOf(obj);
    }
}
