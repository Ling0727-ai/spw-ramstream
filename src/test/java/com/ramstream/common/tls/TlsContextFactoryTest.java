package com.ramstream.common.tls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;

class TlsContextFactoryTest {

    @Test
    void validatesCertPinHexFormatAndNormalizesColons() {
        String raw = "AA:BB:CC:DD:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB";
        TlsPolicy.CertPin pin = new TlsPolicy.CertPin(raw);
        assertEquals(64, pin.sha256Hex().length());
        assertEquals(raw.replace(":", "").toLowerCase(), pin.sha256Hex());

        assertThrows(IllegalArgumentException.class, () -> new TlsPolicy.CertPin("not-a-sha256"));
    }

    @Test
    void createsIsolatedContextsWithoutMutatingDefault() throws Exception {
        SSLContext defaultCtx = SSLContext.getDefault();

        var strict = TlsContextFactory.create(TlsPolicy.strict());
        var insecure = TlsContextFactory.create(new TlsPolicy.InsecureAllowSelfSigned());

        assertNotSame(defaultCtx, strict.sslContext());
        assertNotSame(defaultCtx, insecure.sslContext());
        assertTrue(insecure.hostnameVerifier().verify("nas.local", null));
    }

    @Test
    void failsFastForMissingCustomCaFile() {
        Path missing = Path.of("non-existent-ca-cert.pem");
        assertThrows(IOException.class, () -> TlsContextFactory.create(new TlsPolicy.CustomCa(missing)));
    }
}
