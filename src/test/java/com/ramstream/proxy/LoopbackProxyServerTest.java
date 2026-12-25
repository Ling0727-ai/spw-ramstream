package com.ramstream.proxy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ramstream.proxy.LoopbackProxyData.ProxyConfig;
import com.ramstream.source.memory.InMemoryAudioSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class LoopbackProxyServerTest {

    @Test
    void servesHeadFullPartialAndSecurityChecks() throws Exception {
        byte[] sample = new byte[1024];
        for (int i = 0; i < sample.length; i++) {
            sample[i] = (byte) (i & 0xFF);
        }

        try (InMemoryAudioSource source = new InMemoryAudioSource("track-1", "test.flac", "audio/flac", sample);
                LoopbackProxyServer server = new LoopbackProxyServer(new ProxyConfig(128))) {

            String url = server.registerSource(source);
            assertTrue(url.startsWith("http://127.0.0.1:" + server.port() + "/"));

            HttpClient client = HttpClient.newHttpClient();

            // HEAD
            HttpResponse<Void> headResp = client.send(
                    HttpRequest.newBuilder(URI.create(url)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(200, headResp.statusCode());
            assertEquals("bytes", headResp.headers().firstValue("Accept-Ranges").orElse(""));
            assertEquals("audio/flac", headResp.headers().firstValue("Content-Type").orElse(""));
            assertEquals("1024", headResp.headers().firstValue("Content-Length").orElse(""));

            // Full GET
            HttpResponse<byte[]> fullResp = client.send(
                    HttpRequest.newBuilder(URI.create(url)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, fullResp.statusCode());
            assertArrayEquals(sample, fullResp.body());

            // Partial Range GET (crosses multiple 128-byte slices)
            HttpResponse<byte[]> rangeResp = client.send(
                    HttpRequest.newBuilder(URI.create(url)).header("Range", "bytes=100-499").GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(206, rangeResp.statusCode());
            assertEquals("bytes 100-499/1024", rangeResp.headers().firstValue("Content-Range").orElse(""));
            assertArrayEquals(Arrays.copyOfRange(sample, 100, 500), rangeResp.body());

            // Suffix Range GET
            HttpResponse<byte[]> suffixResp = client.send(
                    HttpRequest.newBuilder(URI.create(url)).header("Range", "bytes=-32").GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(206, suffixResp.statusCode());
            assertEquals("bytes 992-1023/1024", suffixResp.headers().firstValue("Content-Range").orElse(""));
            assertArrayEquals(Arrays.copyOfRange(sample, 992, 1024), suffixResp.body());

            // Unsatisfiable Range
            HttpResponse<Void> unsatisfiableResp = client.send(
                    HttpRequest.newBuilder(URI.create(url)).header("Range", "bytes=2000-").GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(416, unsatisfiableResp.statusCode());
            assertEquals("bytes */1024", unsatisfiableResp.headers().firstValue("Content-Range").orElse(""));

            // Wrong token must return 404
            String badUrl = "http://127.0.0.1:" + server.port() + "/00000000000000000000000000000000/track-1/test.flac";
            HttpResponse<Void> badTokenResp = client.send(
                    HttpRequest.newBuilder(URI.create(badUrl)).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(404, badTokenResp.statusCode());

            // POST must return 405
            HttpResponse<Void> postResp = client.send(
                    HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(405, postResp.statusCode());
        }
    }
}
