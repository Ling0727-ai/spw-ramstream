package com.ramstream.source.memory;

import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.AudioSourceData.RangeSlice;
import com.ramstream.source.shared.SeekableAudioSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;

/**
 * Step 1 PoC 专用纯内存音源：将文件一次性读入 byte[]，不产生任何临时文件。
 * 注意：仅用于回环 HTTP Range 兼容性验证；正式远程大文件由分块缓存承载。
 */
public final class InMemoryAudioSource implements SeekableAudioSource {

    private static final byte[] EMPTY = new byte[0];

    private final String sourceId;
    private final String displayName;
    private final String contentType;
    private volatile byte[] payload;

    public InMemoryAudioSource(String sourceId, String displayName, String contentType, byte[] payload) {
        this.sourceId = requireNonBlank(sourceId, "sourceId");
        this.displayName = requireNonBlank(displayName, "displayName");
        this.contentType = requireNonBlank(contentType, "contentType");
        this.payload = Objects.requireNonNull(payload, "payload must not be null");
    }

    public static InMemoryAudioSource fromFile(Path filePath) throws IOException {
        Objects.requireNonNull(filePath, "filePath must not be null");
        if (!Files.isRegularFile(filePath)) {
            throw new IOException("Audio file does not exist or is not a regular file: " + filePath);
        }
        String fileName = filePath.getFileName().toString();
        byte[] bytes = Files.readAllBytes(filePath);
        return new InMemoryAudioSource("poc-" + fileName, fileName, guessContentType(fileName), bytes);
    }

    @Override
    public String sourceId() {
        return sourceId;
    }

    @Override
    public String displayName() {
        return displayName;
    }

    @Override
    public String contentType() {
        return contentType;
    }

    @Override
    public long length() {
        byte[] current = payload;
        return current == null ? 0L : current.length;
    }

    @Override
    public boolean supportsRange() {
        return true;
    }

    @Override
    public RangeSlice readRange(ByteRange range) throws IOException {
        Objects.requireNonNull(range, "range must not be null");
        byte[] current = payload;
        if (current == null) {
            throw new IOException("InMemoryAudioSource is closed: " + sourceId);
        }
        if (range.offset() >= current.length || range.length() == 0) {
            return new RangeSlice(range.offset(), EMPTY);
        }
        int start = (int) range.offset();
        int available = current.length - start;
        int count = Math.min(available, range.length());
        return new RangeSlice(range.offset(), Arrays.copyOfRange(current, start, start + count));
    }

    @Override
    public void close() {
        payload = null;
    }

    static String guessContentType(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".flac")) {
            return "audio/flac";
        }
        if (lower.endsWith(".wav")) {
            return "audio/wav";
        }
        if (lower.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (lower.endsWith(".m4a") || lower.endsWith(".mp4")) {
            return "audio/mp4";
        }
        if (lower.endsWith(".ogg") || lower.endsWith(".opus")) {
            return "audio/ogg";
        }
        if (lower.endsWith(".dsf") || lower.endsWith(".dff")) {
            return "application/octet-stream";
        }
        return "application/octet-stream";
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value;
    }
}
