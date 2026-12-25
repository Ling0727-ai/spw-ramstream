package com.ramstream.metadata;

import com.ramstream.metadata.TagData.AudioMetadata;
import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.SeekableAudioSource;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 仅通过 Range 读取首尾小块解析元信息：
 * <ul>
 *   <li>头部：FLAC Vorbis Comment、MP3 ID3v2.3/2.4 (TIT2/TPE1/TALB)</li>
 *   <li>尾部：MP3 ID3v1 (128 字节)</li>
 * </ul>
 * 非 Range 源或解析失败时优雅回退到文件名。
 */
public final class RangeTagParser implements TagParser {

    private static final int MAX_HEAD_PROBE_BYTES = 128 * 1024;
    private static final int ID3V1_LENGTH = 128;

    @Override
    public AudioMetadata parse(SeekableAudioSource source) {
        Objects.requireNonNull(source, "source must not be null");
        AudioMetadata fallback = AudioMetadata.fallback(source.displayName(), source.length());
        if (!source.supportsRange() || source.length() < 4) {
            return fallback;
        }

        try {
            int headLen = (int) Math.min(source.length(), MAX_HEAD_PROBE_BYTES);
            byte[] head = source.readRange(new ByteRange(0L, headLen)).data();

            AudioMetadata flac = tryParseFlac(head, fallback);
            if (flac != null) {
                return flac;
            }
            AudioMetadata id3v2 = tryParseId3v2(head, fallback);
            if (id3v2 != null) {
                return id3v2;
            }
            if (source.length() >= ID3V1_LENGTH) {
                byte[] tail = source.readRange(new ByteRange(source.length() - ID3V1_LENGTH, ID3V1_LENGTH)).data();
                AudioMetadata id3v1 = tryParseId3v1(tail, fallback);
                if (id3v1 != null) {
                    return id3v1;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 解析失败不影响播放，直接回退文件名
        }
        return fallback;
    }

    private static AudioMetadata tryParseFlac(byte[] head, AudioMetadata fallback) {
        if (head.length < 8
                || head[0] != 'f'
                || head[1] != 'L'
                || head[2] != 'a'
                || head[3] != 'C') {
            return null;
        }
        int pos = 4;
        while (pos + 4 <= head.length) {
            int headerByte = head[pos] & 0xFF;
            boolean isLast = (headerByte & 0x80) != 0;
            int blockType = headerByte & 0x7F;
            int blockLen = ((head[pos + 1] & 0xFF) << 16)
                    | ((head[pos + 2] & 0xFF) << 8)
                    | (head[pos + 3] & 0xFF);
            pos += 4;
            if (pos + blockLen > head.length) {
                break;
            }
            if (blockType == 4) {
                Map<String, String> comments = parseVorbisComments(head, pos, blockLen);
                return new AudioMetadata(
                        nonBlankOr(comments.get("title"), fallback.title()),
                        nonBlankOr(comments.get("artist"), ""),
                        nonBlankOr(comments.get("album"), ""),
                        "flac",
                        fallback.fileSizeBytes());
            }
            pos += blockLen;
            if (isLast) {
                break;
            }
        }
        return new AudioMetadata(fallback.title(), "", "", "flac", fallback.fileSizeBytes());
    }

    private static Map<String, String> parseVorbisComments(byte[] buf, int start, int length) {
        Map<String, String> map = new HashMap<>();
        int end = start + length;
        int pos = start;
        if (pos + 4 > end) {
            return map;
        }
        int vendorLen = readIntLE(buf, pos);
        pos += 4 + Math.max(0, vendorLen);
        if (pos + 4 > end) {
            return map;
        }
        int count = readIntLE(buf, pos);
        pos += 4;
        for (int i = 0; i < count && pos + 4 <= end; i++) {
            int entryLen = readIntLE(buf, pos);
            pos += 4;
            if (entryLen < 0 || pos + entryLen > end) {
                break;
            }
            String kv = new String(buf, pos, entryLen, StandardCharsets.UTF_8);
            pos += entryLen;
            int eq = kv.indexOf('=');
            if (eq > 0) {
                map.put(kv.substring(0, eq).toLowerCase(Locale.ROOT), kv.substring(eq + 1).trim());
            }
        }
        return map;
    }

    private static AudioMetadata tryParseId3v2(byte[] head, AudioMetadata fallback) {
        if (head.length < 10
                || head[0] != 'I'
                || head[1] != 'D'
                || head[2] != '3') {
            return null;
        }
        int majorVersion = head[3] & 0xFF;
        if (majorVersion != 3 && majorVersion != 4) {
            return null;
        }
        int tagSize = readSynchsafeInt(head, 6);
        int limit = Math.min(head.length, 10 + tagSize);
        int pos = 10;

        String title = null;
        String artist = null;
        String album = null;

        while (pos + 10 <= limit) {
            if (head[pos] == 0) {
                break;
            }
            String frameId = new String(head, pos, 4, StandardCharsets.US_ASCII);
            int frameSize = majorVersion == 4 ? readSynchsafeInt(head, pos + 4) : readIntBE(head, pos + 4);
            pos += 10;
            if (frameSize <= 0 || pos + frameSize > limit) {
                break;
            }
            if ("TIT2".equals(frameId) || "TPE1".equals(frameId) || "TALB".equals(frameId)) {
                String value = decodeId3Text(head, pos, frameSize);
                switch (frameId) {
                    case "TIT2" -> title = value;
                    case "TPE1" -> artist = value;
                    case "TALB" -> album = value;
                    default -> {
                    }
                }
            }
            pos += frameSize;
        }

        return new AudioMetadata(
                nonBlankOr(title, fallback.title()),
                nonBlankOr(artist, ""),
                nonBlankOr(album, ""),
                fallback.format(),
                fallback.fileSizeBytes());
    }

    private static AudioMetadata tryParseId3v1(byte[] tail, AudioMetadata fallback) {
        if (tail.length < ID3V1_LENGTH
                || tail[0] != 'T'
                || tail[1] != 'A'
                || tail[2] != 'G') {
            return null;
        }
        String title = trimNulls(new String(tail, 3, 30, StandardCharsets.ISO_8859_1));
        String artist = trimNulls(new String(tail, 33, 30, StandardCharsets.ISO_8859_1));
        String album = trimNulls(new String(tail, 63, 30, StandardCharsets.ISO_8859_1));
        return new AudioMetadata(
                nonBlankOr(title, fallback.title()),
                nonBlankOr(artist, ""),
                nonBlankOr(album, ""),
                fallback.format(),
                fallback.fileSizeBytes());
    }

    private static String decodeId3Text(byte[] buf, int offset, int length) {
        if (length <= 1) {
            return "";
        }
        int encoding = buf[offset] & 0xFF;
        Charset charset = switch (encoding) {
            case 1 -> StandardCharsets.UTF_16;
            case 2 -> StandardCharsets.UTF_16BE;
            case 3 -> StandardCharsets.UTF_8;
            default -> StandardCharsets.ISO_8859_1;
        };
        return trimNulls(new String(buf, offset + 1, length - 1, charset));
    }

    private static String trimNulls(String value) {
        int end = value.length();
        while (end > 0 && (value.charAt(end - 1) == '\0' || Character.isWhitespace(value.charAt(end - 1)))) {
            end--;
        }
        return value.substring(0, end).trim();
    }

    private static int readSynchsafeInt(byte[] buf, int offset) {
        return ((buf[offset] & 0x7F) << 21)
                | ((buf[offset + 1] & 0x7F) << 14)
                | ((buf[offset + 2] & 0x7F) << 7)
                | (buf[offset + 3] & 0x7F);
    }

    private static int readIntBE(byte[] buf, int offset) {
        return ((buf[offset] & 0xFF) << 24)
                | ((buf[offset + 1] & 0xFF) << 16)
                | ((buf[offset + 2] & 0xFF) << 8)
                | (buf[offset + 3] & 0xFF);
    }

    private static int readIntLE(byte[] buf, int offset) {
        return (buf[offset] & 0xFF)
                | ((buf[offset + 1] & 0xFF) << 8)
                | ((buf[offset + 2] & 0xFF) << 16)
                | ((buf[offset + 3] & 0xFF) << 24);
    }

    private static String nonBlankOr(String candidate, String fallback) {
        return candidate != null && !candidate.isBlank() ? candidate : fallback;
    }
}
