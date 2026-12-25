package com.ramstream.webui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ramstream.cache.CacheData.CacheConfig;
import com.ramstream.cache.LruChunkCache;
import com.ramstream.common.config.SourceConfigStore;
import com.ramstream.proxy.LoopbackProxyServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagementHandlerTest {

    @TempDir
    Path tempDir;

    @Test
    void servesOfflineUiAndMasksPasswordsOnCrud(@TempDir Path dir) throws Exception {
        LruChunkCache cache = new LruChunkCache(CacheConfig.defaults());
        SourceConfigStore store = new SourceConfigStore(dir);
        try (LoopbackProxyServer server = new LoopbackProxyServer();
                ManagementHandler handler = new ManagementHandler(store, cache, server)) {
            server.setManagementHandler(handler);
            String uiUrl = server.managementUiUrl();
            String baseUrl = uiUrl.substring(0, uiUrl.length() - 3);
            HttpClient client = HttpClient.newHttpClient();

            // UI HTML
            HttpResponse<String> uiResp = client.send(
                    HttpRequest.newBuilder(URI.create(uiUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, uiResp.statusCode());
            assertTrue(uiResp.body().contains("Salt RAMStream 本机控制台"));

            // Status API
            HttpResponse<String> statusResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/status")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, statusResp.statusCode());
            assertTrue(statusResp.body().contains("\"port\":" + server.port()));

            // Create WebDAV source with password
            String createBody = """
                    {"id":"nas1","name":"Home NAS","type":"webdav","url":"https://nas.local:5006/music/","username":"alice","password":"super-secret-password","tls_policy":"strict"}
                    """;
            HttpResponse<String> createResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sources"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(createBody))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, createResp.statusCode());
            assertFalse(createResp.body().contains("super-secret-password"));
            assertTrue(createResp.body().contains("\"hasPassword\":true"));

            // List returns masked password
            HttpResponse<String> listResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sources")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, listResp.statusCode());
            assertFalse(listResp.body().contains("super-secret-password"));
            assertTrue(listResp.body().contains("Home NAS"));

            // Delete
            HttpResponse<String> delResp = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/sources/nas1")).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, delResp.statusCode());
            assertTrue(store.loadAll().isEmpty());
        }
    }
}
