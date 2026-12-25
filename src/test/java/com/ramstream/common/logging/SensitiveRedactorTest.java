package com.ramstream.common.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

class SensitiveRedactorTest {

    @Test
    void redactsCredentialsTokensAndQuerySecrets() {
        String raw = "https://alice:secret@nas.local/music.flac?token=abc123&sig=xyz";
        String redacted = SensitiveRedactor.redact(raw);
        assertFalse(redacted.contains("secret"));
        assertFalse(redacted.contains("abc123"));
        assertFalse(redacted.contains("xyz"));
        assertEquals("https://***@nas.local/music.flac?token=***&sig=***", redacted);

        String loopback = "http://127.0.0.1:54321/0123456789abcdef0123456789abcdef/poc-a.flac/a.flac";
        assertEquals(
                "http://127.0.0.1:54321/<redacted-token>/poc-a.flac/a.flac",
                SensitiveRedactor.redact(loopback));
    }
}
