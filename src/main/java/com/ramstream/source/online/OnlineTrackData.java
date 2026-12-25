package com.ramstream.source.online;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 在线音乐平台标准化模型（网易云 wy / QQ 音乐 tx / 酷狗 kg）。
 */
public final class OnlineTrackData {

    private OnlineTrackData() {
    }

    public enum OnlinePlatform {
        WY("wy", "网易云"),
        TX("tx", "QQ音乐"),
        KG("kg", "酷狗");

        private final String lxKey;
        private final String displayName;

        OnlinePlatform(String lxKey, String displayName) {
            this.lxKey = lxKey;
            this.displayName = displayName;
        }

        public String lxKey() {
            return lxKey;
        }

        public String displayName() {
            return displayName;
        }

        public static OnlinePlatform fromLxKey(String key) {
            if (key == null) {
                throw new IllegalArgumentException("platform key must not be null");
            }
            String lower = key.trim().toLowerCase(Locale.ROOT);
            for (OnlinePlatform p : values()) {
                if (p.lxKey.equals(lower)) {
                    return p;
                }
            }
            throw new IllegalArgumentException("Unsupported platform key: " + key);
        }
    }

    public record OnlineTrack(
            OnlinePlatform platform,
            String songId,
            String title,
            String artist,
            String album,
            long durationMs,
            String picUrl,
            String extraHash) {

        public OnlineTrack {
            Objects.requireNonNull(platform, "platform must not be null");
            if (songId == null || songId.isBlank()) {
                throw new IllegalArgumentException("songId must not be blank");
            }
            title = title == null || title.isBlank() ? songId : title.trim();
            artist = artist == null ? "" : artist.trim();
            album = album == null ? "" : album.trim();
            durationMs = Math.max(0L, durationMs);
            picUrl = picUrl == null ? "" : picUrl.trim();
            extraHash = extraHash == null ? "" : extraHash.trim();
        }

        public String stableId() {
            return "online:" + platform.lxKey() + ":" + songId;
        }
    }

    public static final List<String> DEFAULT_QUALITIES = List.of("flac", "320k", "128k");
}
