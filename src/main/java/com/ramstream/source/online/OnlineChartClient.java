package com.ramstream.source.online;

import com.ramstream.common.json.MiniJson;
import com.ramstream.source.online.OnlineTrackData.OnlinePlatform;
import com.ramstream.source.online.OnlineTrackData.OnlineTrack;
import java.io.IOException;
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
 * 网易云 / QQ 音乐 / 酷狗 热门排行榜拉取客户端。
 * 复用 OnlineSearchClient 的 OkHttpClient 与 OnlineTrack 模型。
 */
public final class OnlineChartClient {

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    public record ChartDef(String id, OnlinePlatform platform, String label, String remoteId) {
    }

    public static final List<ChartDef> BUILTIN_CHARTS = List.of(
            new ChartDef("wy-hot", OnlinePlatform.WY, "网易热歌", "3778678"),
            new ChartDef("wy-soar", OnlinePlatform.WY, "网易飙升", "19723756"),
            new ChartDef("wy-new", OnlinePlatform.WY, "网易新歌", "3779629"),
            new ChartDef("tx-hot", OnlinePlatform.TX, "QQ热歌", "26"),
            new ChartDef("tx-soar", OnlinePlatform.TX, "QQ飙升", "62"),
            new ChartDef("kg-top500", OnlinePlatform.KG, "酷狗TOP500", "8888"),
            new ChartDef("kg-soar", OnlinePlatform.KG, "酷狗飙升", "6666"));

    private final OkHttpClient client;

    public OnlineChartClient(OkHttpClient client) {
        this.client = Objects.requireNonNull(client, "client must not be null");
    }

    public List<OnlineTrack> fetchChart(String chartId, int limit) throws IOException {
        ChartDef chart = BUILTIN_CHARTS.stream()
                .filter(c -> c.id().equals(chartId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未知排行榜: " + chartId));
        int safeLimit = Math.max(1, Math.min(limit, 100));
        return switch (chart.platform()) {
            case WY -> fetchNetEaseChart(chart.remoteId(), safeLimit);
            case TX -> fetchQqChart(chart.remoteId(), safeLimit);
            case KG -> fetchKugouChart(chart.remoteId(), safeLimit);
        };
    }

    private List<OnlineTrack> fetchNetEaseChart(String playlistId, int limit) throws IOException {
        String url = "https://music.163.com/api/playlist/detail?id=" + playlistId;
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://music.163.com/")
                .get()
                .build();
        Map<String, Object> root = MiniJson.parseObject(executeText(req));
        Map<String, Object> result = asMap(root.get("result"));
        List<Object> tracks = asList(result.get("tracks"));

        List<OnlineTrack> list = new ArrayList<>(Math.min(tracks.size(), limit));
        for (int i = 0; i < tracks.size() && i < limit; i++) {
            Map<String, Object> song = asMap(tracks.get(i));
            String id = str(song.get("id"));
            if (id.isEmpty()) {
                continue;
            }
            String title = str(song.get("name"));
            String artist = asList(song.get("artists")).stream()
                    .map(OnlineChartClient::asMap)
                    .map(a -> str(a.get("name")))
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.joining(" / "));
            String album = str(asMap(song.get("album")).get("name"));
            String picUrl = str(asMap(song.get("album")).get("picUrl"));
            long durationMs = longVal(song.get("duration"));
            list.add(new OnlineTrack(OnlinePlatform.WY, id, title, artist, album, durationMs, picUrl, ""));
        }
        return list;
    }

    private List<OnlineTrack> fetchQqChart(String topId, int limit) throws IOException {
        String url = "https://c.y.qq.com/v8/fcg-bin/fcg_v8_toplist_cp.fcg?topid="
                + topId + "&format=json&inCharset=utf8&outCharset=utf-8&platform=yqq&page=detail&type=top&song_begin=0&song_num="
                + limit;
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://y.qq.com/")
                .get()
                .build();
        Map<String, Object> root = MiniJson.parseObject(executeText(req));
        List<Object> songList = asList(root.get("songlist"));

        List<OnlineTrack> list = new ArrayList<>(Math.min(songList.size(), limit));
        for (int i = 0; i < songList.size() && i < limit; i++) {
            Map<String, Object> wrapper = asMap(songList.get(i));
            Map<String, Object> data = asMap(wrapper.get("data"));
            String mid = str(data.get("songmid"));
            if (mid.isEmpty()) {
                continue;
            }
            String title = str(data.get("songname"));
            String artist = asList(data.get("singer")).stream()
                    .map(OnlineChartClient::asMap)
                    .map(s -> str(s.get("name")))
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.joining(" / "));
            String album = str(data.get("albumname"));
            String albumMid = str(data.get("albummid"));
            String picUrl = albumMid.isEmpty()
                    ? ""
                    : "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + albumMid + ".jpg";
            long durationSec = longVal(data.get("interval"));
            list.add(new OnlineTrack(OnlinePlatform.TX, mid, title, artist, album, durationSec * 1000L, picUrl, ""));
        }
        return list;
    }

    private List<OnlineTrack> fetchKugouChart(String rankId, int limit) throws IOException {
        String url = "https://mobilecdn.kugou.com/api/v3/rank/song?rankid="
                + rankId + "&page=1&pagesize=" + limit + "&json=true";
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://www.kugou.com/")
                .get()
                .build();
        Map<String, Object> root = MiniJson.parseObject(executeText(req));
        Map<String, Object> data = asMap(root.get("data"));
        List<Object> infoList = asList(data.get("info"));

        List<OnlineTrack> list = new ArrayList<>(Math.min(infoList.size(), limit));
        for (int i = 0; i < infoList.size() && i < limit; i++) {
            Map<String, Object> song = asMap(infoList.get(i));
            String hash = str(song.get("hash"));
            if (hash.isEmpty()) {
                continue;
            }
            String filename = str(song.get("filename"));
            String title = filename;
            String artist = "";
            int dash = filename.indexOf(" - ");
            if (dash > 0) {
                artist = filename.substring(0, dash).trim();
                title = filename.substring(dash + 3).trim();
            }
            long durationSec = longVal(song.get("duration"));
            String albumId = str(song.get("album_id"));
            list.add(new OnlineTrack(OnlinePlatform.KG, hash, title, artist, "", durationSec * 1000L, "", albumId));
        }
        return list;
    }

    private String executeText(Request request) throws IOException {
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("排行榜加载失败: HTTP " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("排行榜响应为空");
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
}
