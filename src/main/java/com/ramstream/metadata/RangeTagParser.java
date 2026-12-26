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
 * 仅通过 Range 读取元信息区块：
 * <ul>
 *   <li>FLAC：按 metadata block 头跳跃定位 VORBIS_COMMENT（含 LYRICS/UNSYNCEDLYRICS）与 PICTURE 封面</li>
 *   <li>MP3 ID3v2.3/2.4：解析 TIT2/TPE1/TALB、USLT 内嵌歌词与 APIC 内嵌封面</li>
 *   <li>尾部：MP3 ID3v1 (128 字节)</li>
 * </ul>
 * 非 Range 源或解析失败时优雅回退到文件名。
 */
public final class RangeTagParser implements TagParser {

    private static final int MAX_HEAD_PROBE_BYTES = 256 * 1024;
    private static final int MAX_VORBIS_BLOCK_BYTES = 512 * 1024;
    private static final int MAX_COVER_BYTES = 4 * 1024 * 1024;
    private static final int ID3V1_LENGTH = 128;

    @Override
    public AudioMetadata parse(SeekableAudioSource source) {
        Objects.requireNonNull(source, "source must not be null");
        AudioMetadata fallback = AudioMetadata.fallback(source.displayName(), source.length());
        if (!source.supportsRange() || source.length() < 4) {
            return fallback;
        }

        try {
            byte[] magic = source.readRange(new ByteRange(0L, 4)).data();
            if (isFlacMagic(magic)) {
                return parseFlacStream(source, fallback);
            }

            int headLen = (int) Math.min(source.length(), MAX_HEAD_PROBE_BYTES);
            byte[] head = source.readRange(new ByteRange(0L, headLen)).data();

            AudioMetadata id3v2 = tryParseId3v2(head, source, fallback);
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

    private static boolean isFlacMagic(byte[] b) {
        return b.length >= 4 && b[0] == 'f' && b[1] == 'L' && b[2] == 'a' && b[3] == 'C';
    }

    private static AudioMetadata parseFlacStream(SeekableAudioSource source, AudioMetadata fallback)
            throws IOException {
        String title = fallback.title();
        String artist = "";
        String album = "";
        String lyrics = "";
        byte[] cover = null;
        int coverType = -1;

        long pos = 4L;
        long totalLen = source.length();
        int blocks = 0;
        while (pos + 4 <= totalLen && blocks++ < 64) {
            byte[] hdr = source.readRange(new ByteRange(pos, 4)).data();
            if (hdr.length < 4) {
                break;
            }
            int headerByte = hdr[0] & 0xFF;
            boolean isLast = (headerByte & 0x80) != 0;
            int blockType = headerByte & 0x7F;
            int blockLen = ((hdr[1] & 0xFF) << 16)
                    | ((hdr[2] & 0xFF) << 8)
                    | (hdr[3] & 0xFF);
            pos += 4;
            if (blockLen < 0 || pos + blockLen > totalLen) {
                break;
            }
            if (blockType == 4 && blockLen <= MAX_VORBIS_BLOCK_BYTES) {
                byte[] block = source.readRange(new ByteRange(pos, blockLen)).data();
                Map<String, String> comments = parseVorbisComments(block, 0, block.length);
                title = nonBlankOr(comments.get("title"), title);
                artist = nonBlankOr(comments.get("artist"), artist);
                album = nonBlankOr(comments.get("album"), album);
                String embeddedLyrics = firstNonBlank(
                        comments.get("lyrics"),
                        comments.get("unsyncedlyrics"),
                        comments.get("lyric"));
                if (!embeddedLyrics.isBlank()) {
                    lyrics = embeddedLyrics;
                }
            } else if (blockType == 6 && blockLen <= MAX_COVER_BYTES && (cover == null || coverType != 3)) {
                byte[] block = source.readRange(new ByteRange(pos, blockLen)).data();
                FlacPicture pic = parseFlacPicture(block);
                if (pic != null && (cover == null || (pic.pictureType == 3 && coverType != 3))) {
                    cover = pic.data;
                    coverType = pic.pictureType;
                }
            }
            pos += blockLen;
            if (isLast) {
                break;
            }
        }
        return new AudioMetadata(title, artist, album, "flac", fallback.fileSizeBytes(), lyrics, cover);
    }

    private record FlacPicture(int pictureType, byte[] data) {}

    private static FlacPicture parseFlacPicture(byte[] buf) {
        if (buf.length < 32) {
            return null;
        }
        int pos = 0;
        int picType = readIntBE(buf, pos);
        pos += 4;
        int mimeLen = readIntBE(buf, pos);
        pos += 4;
        if (mimeLen < 0 || pos + mimeLen + 4 > buf.length) {
            return null;
        }
        pos += mimeLen;
        int descLen = readIntBE(buf, pos);
        pos += 4;
        if (descLen < 0 || pos + descLen + 20 > buf.length) {
            return null;
        }
        pos += descLen;
        pos += 16; // width, height, depth, colors
        int dataLen = readIntBE(buf, pos);
        pos += 4;
        if (dataLen <= 0 || dataLen > MAX_COVER_BYTES || pos + dataLen > buf.length) {
            return null;
        }
        byte[] data = new byte[dataLen];
        System.arraycopy(buf, pos, data, 0, dataLen);
        return new FlacPicture(picType, data);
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

    private static AudioMetadata tryParseId3v2(byte[] head, SeekableAudioSource source, AudioMetadata fallback) {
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
        int tagEnd = (int) Math.min(source.length(), 10L + tagSize);

        // 若 ID3v2 标签大于初始探测块且不超过封面/歌词预算，按需补读一次完整头部标签区
        byte[] buf = head;
        if (tagEnd > buf.length && tagEnd <= MAX_COVER_BYTES + MAX_HEAD_PROBE_BYTES) {
            try {
                buf = source.readRange(new ByteRange(0L, tagEnd)).data();
            } catch (IOException | RuntimeException ignored) {
                buf = head;
            }
        }
        int limit = Math.min(buf.length, tagEnd);
        int pos = 10;

        String title = null;
        String artist = null;
        String album = null;
        String lyrics = "";
        byte[] cover = null;

        while (pos + 10 <= limit) {
            if (buf[pos] == 0) {
                break;
            }
            String frameId = new String(buf, pos, 4, StandardCharsets.US_ASCII);
            int frameSize = majorVersion == 4 ? readSynchsafeInt(buf, pos + 4) : readIntBE(buf, pos + 4);
            pos += 10;
            if (frameSize <= 0 || pos + frameSize > limit) {
                break;
            }
            switch (frameId) {
                case "TIT2" -> title = decodeId3Text(buf, pos, frameSize);
                case "TPE1" -> artist = decodeId3Text(buf, pos, frameSize);
                case "TALB" -> album = decodeId3Text(buf, pos, frameSize);
                case "USLT" -> {
                    String parsed = decodeId3Uslt(buf, pos, frameSize);
                    if (!parsed.isBlank() && lyrics.isBlank()) {
                        lyrics = parsed;
                    }
                }
                case "APIC" -> {
                    if (cover == null && frameSize <= MAX_COVER_BYTES) {
                        cover = decodeId3Apic(buf, pos, frameSize);
                    }
                }
                default -> {
                }
            }
            pos += frameSize;
        }

        return new AudioMetadata(
                nonBlankOr(title, fallback.title()),
                nonBlankOr(artist, ""),
                nonBlankOr(album, ""),
                fallback.format(),
                fallback.fileSizeBytes(),
                lyrics,
                cover);
    }

    private static String decodeId3Uslt(byte[] buf, int offset, int length) {
        if (length <= 5) {
            return "";
        }
        int encoding = buf[offset] & 0xFF;
        Charset charset = id3Charset(encoding);
        int start = offset + 4; // skip encoding + 3-byte language
        int end = offset + length;
        int textStart = skipNullTerminated(buf, start, end, encoding);
        if (textStart >= end) {
            return "";
        }
        return trimNulls(new String(buf, textStart, end - textStart, charset));
    }

    private static byte[] decodeId3Apic(byte[] buf, int offset, int length) {
        if (length <= 4) {
            return null;
        }
        int encoding = buf[offset] & 0xFF;
        int end = offset + length;
        int pos = offset + 1;
        // mime type (always ISO-8859-1 null-terminated)
        while (pos < end && buf[pos] != 0) {
            pos++;
        }
        pos++; // skip null
        if (pos >= end) {
            return null;
        }
        pos++; // skip picture type
        pos = skipNullTerminated(buf, pos, end, encoding);
        int imgLen = end - pos;
        if (imgLen <= 0 || imgLen > MAX_COVER_BYTES) {
            return null;
        }
        byte[] img = new byte[imgLen];
        System.arraycopy(buf, pos, img, 0, imgLen);
        return img;
    }

    private static int skipNullTerminated(byte[] buf, int pos, int end, int encoding) {
        if (encoding == 1 || encoding == 2) {
            while (pos + 1 < end) {
                if (buf[pos] == 0 && buf[pos + 1] == 0) {
                    return pos + 2;
                }
                pos += 2;
            }
            return end;
        }
        while (pos < end) {
            if (buf[pos] == 0) {
                return pos + 1;
            }
            pos++;
        }
        return end;
    }

    private static Charset id3Charset(int encoding) {
        return switch (encoding) {
            case 1 -> StandardCharsets.UTF_16;
            case 2 -> StandardCharsets.UTF_16BE;
            case 3 -> StandardCharsets.UTF_8;
            default -> StandardCharsets.ISO_8859_1;
        };
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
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
