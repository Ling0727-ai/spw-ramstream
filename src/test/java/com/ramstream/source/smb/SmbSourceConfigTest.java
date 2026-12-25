package com.ramstream.source.smb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class SmbSourceConfigTest {

    @Test
    void usesDefaultPort445AndValidatesBounds() {
        SmbSourceConfig cfg = SmbSourceConfig.of("nas", "192.168.1.10", "Music", "user", "pass");
        assertEquals(445, cfg.port());
        assertEquals("", cfg.domain());

        assertThrows(
                IllegalArgumentException.class,
                () -> new SmbSourceConfig("nas", "host", 0, "share", "", "u", "p"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SmbSourceConfig("nas", "host", 445, "", "", "u", "p"));
    }
}
