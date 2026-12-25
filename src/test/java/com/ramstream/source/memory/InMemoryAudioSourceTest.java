package com.ramstream.source.memory;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ramstream.source.shared.AudioSourceData.ByteRange;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class InMemoryAudioSourceTest {

    @Test
    void readsSlicesAndRejectsAfterClose() throws Exception {
        byte[] data = {1, 2, 3, 4, 5};
        InMemoryAudioSource source = new InMemoryAudioSource("id", "a.flac", "audio/flac", data);

        assertArrayEquals(new byte[] {2, 3, 4}, source.readRange(new ByteRange(1, 3)).data());
        assertArrayEquals(new byte[] {5}, source.readRange(new ByteRange(4, 10)).data());
        assertEquals(0, source.readRange(new ByteRange(10, 5)).length());

        source.close();
        assertThrows(IOException.class, () -> source.readRange(new ByteRange(0, 1)));
    }
}
