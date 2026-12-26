package com.ramstream.source.lx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ramstream.source.lx.LxScriptData.LxScriptEntry;
import com.ramstream.source.online.OnlineTrackData.OnlinePlatform;
import com.ramstream.source.online.OnlineTrackData.OnlineTrack;
import java.net.URI;
import java.nio.file.Path;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class LxQuickJsRuntimeTest {

    @Test
    void parsesMetadataHeaderFromScript() {
        String script = """
                /**
                 * @name Demo LX Source
                 * @version 2.1.0
                 * @description Test wy/tx/kg resolver
                 */
                """;
        LxScriptEntry meta = LxScriptData.parseMetadata("lx-1", Path.of("demo.js"), script);
        assertEquals("Demo LX Source", meta.name());
        assertEquals("2.1.0", meta.version());
        assertEquals("Test wy/tx/kg resolver", meta.description());
    }

    @Test
    void executesAsyncLxScriptForWyTxKg() throws Exception {
        String mockLxScript = """
                const { EVENT_NAMES, on, send } = globalThis.lx;
                on(EVENT_NAMES.request, async ({ source, action, info }) => {
                  if (action === 'musicUrl') {
                    return `https://example.com/${source}/${info.musicInfo.id}.${info.type}`;
                  }
                  throw new Error('unsupported action');
                });
                send(EVENT_NAMES.inited, {
                  sources: {
                    wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac'] },
                    tx: { type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac'] },
                    kg: { type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac'] },
                  }
                });
                """;
        LxScriptEntry entry = new LxScriptEntry("lx-test", "Mock", "1.0.0", "", "mock.js");
        try (LxQuickJsRuntime runtime = new LxQuickJsRuntime(new OkHttpClient())) {
            runtime.loadScript(entry, mockLxScript);
            assertTrue(runtime.supportedSourcesSummary().contains("wy"));
            assertTrue(runtime.supportedSourcesSummary().contains("tx"));
            assertTrue(runtime.supportedSourcesSummary().contains("kg"));

            URI wyUrl = runtime.resolveMusicUrl(
                    new OnlineTrack(OnlinePlatform.WY, "12345", "Song", "Artist", "Album", 180_000, "", ""),
                    "flac");
            assertEquals("https://example.com/wy/12345.flac", wyUrl.toString());

            URI txUrl = runtime.resolveMusicUrl(
                    new OnlineTrack(OnlinePlatform.TX, "00abc", "Song2", "Artist2", "Album2", 200_000, "", ""),
                    "320k");
            assertEquals("https://example.com/tx/00abc.320k", txUrl.toString());

            URI kgUrl = runtime.resolveMusicUrl(
                    new OnlineTrack(OnlinePlatform.KG, "HASH99", "Song3", "Artist3", "Album3", 210_000, "", ""),
                    "128k");
            assertEquals("https://example.com/kg/HASH99.128k", kgUrl.toString());
        }
    }

    @Test
    void executesMusicFreeCommonJsPlugin() throws Exception {
        String mfScript = """
                const axios = require('axios');
                module.exports = {
                  platform: '网易云音乐',
                  async getMediaSource(musicItem, quality) {
                    if (!axios || typeof axios.get !== 'function') {
                      throw new Error('axios shim missing');
                    }
                    return { url: `https://example.com/mf/${musicItem.id}/${quality}.flac` };
                  }
                };
                """;
        LxScriptEntry entry = new LxScriptEntry("mf-test", "MusicFreeMock", "1.0.0", "", "mf.js");
        try (LxQuickJsRuntime runtime = new LxQuickJsRuntime(new OkHttpClient())) {
            runtime.loadScript(entry, mfScript);
            URI url = runtime.resolveMusicUrl(
                    new OnlineTrack(OnlinePlatform.WY, "777", "Song", "Artist", "Album", 180_000, "", ""),
                    "flac");
            assertEquals("https://example.com/mf/777/lossless.flac", url.toString());
        }
    }
}
