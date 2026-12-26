package com.ramstream.metadata;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ramstream.metadata.TagData.AudioMetadata;
import com.ramstream.source.memory.InMemoryAudioSource;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class RangeTagParserTest {

    private final RangeTagParser parser = new RangeTagParser();

    @Test
    void parsesFlacVorbisComments() throws Exception {
        ByteArrayOutputStream block = new ByteArrayOutputStream();
        writeIntLE(block, 6);
        block.write("libFLAC".getBytes(StandardCharsets.UTF_8), 0, 6);
        writeIntLE(block, 4);
        writeVorbisEntry(block, "TITLE=Nocturne");
        writeVorbisEntry(block, "ARTIST=Chopin");
        writeVorbisEntry(block, "ALBUM=Complete Works");
        writeVorbisEntry(block, "LYRICS=[00:01.00]Hello FLAC lyrics");

        byte[] commentBytes = block.toByteArray();
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        file.write("fLaC".getBytes(StandardCharsets.US_ASCII));
        // isLast=1 (0x80) | blockType=4 (VORBIS_COMMENT)
        file.write(0x84);
        file.write((commentBytes.length >>> 16) & 0xFF);
        file.write((commentBytes.length >>> 8) & 0xFF);
        file.write(commentBytes.length & 0xFF);
        file.write(commentBytes);

        try (InMemoryAudioSource source =
                new InMemoryAudioSource("flac-1", "fallback.flac", "audio/flac", file.toByteArray())) {
            AudioMetadata meta = parser.parse(source);
            assertEquals("Nocturne", meta.title());
            assertEquals("Chopin", meta.artist());
            assertEquals("Complete Works", meta.album());
            assertEquals("flac", meta.format());
            assertEquals("[00:01.00]Hello FLAC lyrics", meta.lyrics());
        }
    }

    @Test
    void parsesId3v2Frames() throws Exception {
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        writeId3v2Frame(frames, "TIT2", "Moonlight");
        writeId3v2Frame(frames, "TPE1", "Beethoven");
        writeId3v2Frame(frames, "TALB", "Sonatas");
        writeId3v2UsltFrame(frames, "[00:05.00]Hello USLT lyrics");

        byte[] frameBytes = frames.toByteArray();
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        file.write("ID3".getBytes(StandardCharsets.US_ASCII));
        file.write(3); // v2.3
        file.write(0);
        file.write(0);
        writeSynchsafeInt(file, frameBytes.length);
        file.write(frameBytes);

        try (InMemoryAudioSource source =
                new InMemoryAudioSource("mp3-1", "song.mp3", "audio/mpeg", file.toByteArray())) {
            AudioMetadata meta = parser.parse(source);
            assertEquals("Moonlight", meta.title());
            assertEquals("Beethoven", meta.artist());
            assertEquals("Sonatas", meta.album());
            assertEquals("[00:05.00]Hello USLT lyrics", meta.lyrics());
        }
    }

    @Test
    void parsesId3v1TailAndFallsBackOnUnknownBytes() throws Exception {
        byte[] id3v1 = new byte[128];
        System.arraycopy("TAG".getBytes(StandardCharsets.US_ASCII), 0, id3v1, 0, 3);
        System.arraycopy("Legacy Title".getBytes(StandardCharsets.ISO_8859_1), 0, id3v1, 3, 12);
        System.arraycopy("Legacy Artist".getBytes(StandardCharsets.ISO_8859_1), 0, id3v1, 33, 13);

        try (InMemoryAudioSource v1 = new InMemoryAudioSource("mp3-v1", "old.mp3", "audio/mpeg", id3v1)) {
            AudioMetadata meta = parser.parse(v1);
            assertEquals("Legacy Title", meta.title());
            assertEquals("Legacy Artist", meta.artist());
        }

        try (InMemoryAudioSource unknown =
                new InMemoryAudioSource("raw-1", "Mystery Track.wav", "audio/wav", new byte[] {1, 2, 3, 4})) {
            AudioMetadata fallback = parser.parse(unknown);
            assertEquals("Mystery Track", fallback.title());
            assertEquals("wav", fallback.format());
        }
    }

    private static void writeVorbisEntry(ByteArrayOutputStream out, String entry) {
        byte[] bytes = entry.getBytes(StandardCharsets.UTF_8);
        writeIntLE(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeId3v2Frame(ByteArrayOutputStream out, String id, String text) {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        out.write(id.getBytes(StandardCharsets.US_ASCII), 0, 4);
        int size = 1 + payload.length;
        out.write((size >>> 24) & 0xFF);
        out.write((size >>> 16) & 0xFF);
        out.write((size >>> 8) & 0xFF);
        out.write(size & 0xFF);
        out.write(0);
        out.write(0);
        out.write(3); // UTF-8
        out.write(payload, 0, payload.length);
    }

    private static void writeId3v2UsltFrame(ByteArrayOutputStream out, String lyrics) {
        byte[] lang = "chi".getBytes(StandardCharsets.US_ASCII);
        byte[] text = lyrics.getBytes(StandardCharsets.UTF_8);
        int size = 1 + 3 + 1 + text.length; // enc + lang + empty desc null + text
        out.write("USLT".getBytes(StandardCharsets.US_ASCII), 0, 4);
        out.write((size >>> 24) & 0xFF);
        out.write((size >>> 16) & 0xFF);
        out.write((size >>> 8) & 0xFF);
        out.write(size & 0xFF);
        out.write(0);
        out.write(0);
        out.write(3); // UTF-8
        out.write(lang, 0, 3);
        out.write(0); // content descriptor terminator
        out.write(text, 0, text.length);
    }

    private static void writeIntLE(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeSynchsafeInt(ByteArrayOutputStream out, int v) {
        out.write((v >>> 21) & 0x7F);
        out.write((v >>> 14) & 0x7F);
        out.write((v >>> 7) & 0x7F);
        out.write(v & 0x7F);
    }
}
