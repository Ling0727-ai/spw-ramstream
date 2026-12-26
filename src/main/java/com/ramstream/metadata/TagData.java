package com.ramstream.metadata;

/**
 * metadata 域轻量音频标签模型。
 */
public final class TagData {

    private TagData() {
    }

    public record AudioMetadata(
            String title,
            String artist,
            String album,
            String format,
            long fileSizeBytes,
            String lyrics,
            byte[] coverBytes) {

        public AudioMetadata(String title, String artist, String album, String format, long fileSizeBytes) {
            this(title, artist, album, format, fileSizeBytes, "", null);
        }

        public AudioMetadata {
            lyrics = lyrics == null ? "" : lyrics;
        }

        public static AudioMetadata fallback(String displayName, long fileSizeBytes) {
            String title = stripExtension(displayName == null ? "Unknown" : displayName);
            return new AudioMetadata(title, "", "", guessFormat(displayName), Math.max(0L, fileSizeBytes));
        }

        private static String stripExtension(String name) {
            int dot = name.lastIndexOf('.');
            return dot > 0 ? name.substring(0, dot) : name;
        }

        private static String guessFormat(String name) {
            if (name == null) {
                return "unknown";
            }
            int dot = name.lastIndexOf('.');
            return dot > 0 && dot < name.length() - 1
                    ? name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT)
                    : "unknown";
        }
    }
}
