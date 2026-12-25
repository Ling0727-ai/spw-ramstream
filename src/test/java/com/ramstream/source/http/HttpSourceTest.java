package com.ramstream.source.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ramstream.proxy.LoopbackProxyData.ProxyConfig;
import com.ramstream.proxy.LoopbackProxyServer;
import com.ramstream.source.memory.InMemoryAudioSource;
import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.RemoteSourceData.RemoteSourceConfig;
import com.ramstream.source.shared.SeekableAudioSource;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class HttpSourceTest {

    @Test
    void probesAndReadsPartialRangesOverHttp() throws Exception {
        byte[] sample = new byte[512];
        for (int i = 0; i < sample.length; i++) {
            sample[i] = (byte) (i & 0xFF);
        }

        try (InMemoryAudioSource backing = new InMemoryAudioSource("http-1", "demo.flac", "audio/flac", sample);
                LoopbackProxyServer server = new LoopbackProxyServer(new ProxyConfig(64))) {
            URI uri = URI.create(server.registerSource(backing));
            OkHttpClient client = HttpClientFactory.create(RemoteSourceConfig.forUrl("test", uri));

            try (SeekableAudioSource remote = HttpSourceFactory.open("remote-1", "demo.flac", uri, client, null)) {
                assertInstanceOf(HttpRangeSource.class, remote);
                assertTrue(remote.supportsRange());
                assertEquals(512, remote.length());
                assertArrayEquals(
                        Arrays.copyOfRange(sample, 100, 260),
                        remote.readRange(new ByteRange(100, 160)).data());
            }
        }
    }

    @Test
    void refreshesExpiredUrlOnceOn410() throws Exception {
        byte[] data = "HELLO_RANGE".getBytes();
        AtomicInteger refreshCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/expired", ex -> {
            ex.sendResponseHeaders(410, -1);
            ex.close();
        });
        server.createContext("/fresh", ex -> {
            ex.getResponseHeaders().set("Content-Range", "bytes 0-4/" + data.length);
            ex.sendResponseHeaders(206, 5);
            ex.getResponseBody().write(Arrays.copyOfRange(data, 0, 5));
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            URI expiredUri = URI.create("http://127.0.0.1:" + port + "/expired");
            URI freshUri = URI.create("http://127.0.0.1:" + port + "/fresh");
            OkHttpClient client = HttpClientFactory.create(RemoteSourceConfig.forUrl("refresh", expiredUri));

            try (HttpRangeSource source = new HttpRangeSource(
                    "r1",
                    "demo.mp3",
                    "audio/mpeg",
                    data.length,
                    expiredUri,
                    client,
                    old -> {
                        refreshCount.incrementAndGet();
                        return freshUri;
                    })) {
                byte[] slice = source.readRange(new ByteRange(0, 5)).data();
                assertArrayEquals("HELLO".getBytes(), slice);
                assertEquals(1, refreshCount.get());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fallsBackToSequentialStreamWithBoundedRingBuffer() throws Exception {
        byte[] data = new byte[64];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i + 1);
        }
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/stream", ex -> {
            ex.getResponseHeaders().set("Accept-Ranges", "none");
            ex.sendResponseHeaders(200, data.length);
            ex.getResponseBody().write(data);
            ex.close();
        });
        server.start();
        try {
            URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/stream");
            OkHttpClient client = HttpClientFactory.create(RemoteSourceConfig.forUrl("stream", uri));

            try (HttpStreamSource stream = new HttpStreamSource("s1", "live.mp3", "audio/mpeg", 64, uri, client, 16)) {
                assertArrayEquals(
                        Arrays.copyOfRange(data, 0, 10),
                        stream.readRange(new ByteRange(0, 10)).data());
                // 推进超过 16 字节环形缓冲窗口
                assertArrayEquals(
                        Arrays.copyOfRange(data, 20, 30),
                        stream.readRange(new ByteRange(20, 10)).data());
                // 回退到已淘汰的偏移应抛出清晰异常
                assertThrows(IOException.class, () -> stream.readRange(new ByteRange(0, 4)));
            }
        } finally {
            server.stop(0);
        }
    }
}
