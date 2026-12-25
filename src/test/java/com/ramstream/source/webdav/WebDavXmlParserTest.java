package com.ramstream.source.webdav;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ramstream.source.shared.RemoteSourceData.RemoteEntry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class WebDavXmlParserTest {

    @Test
    void parsesDirectoryAndAudioEntriesAndSkipsSelf() throws Exception {
        String xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>/dav/music/</D:href>
                    <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/dav/music/Albums/</D:href>
                    <D:propstat><D:prop><D:displayname>Albums</D:displayname><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/dav/music/Track%2001.flac</D:href>
                    <D:propstat><D:prop>
                      <D:displayname>Track 01.flac</D:displayname>
                      <D:getcontentlength>40960000</D:getcontentlength>
                      <D:getcontenttype>audio/flac</D:getcontenttype>
                    </D:prop></D:propstat>
                  </D:response>
                </D:multistatus>
                """;

        List<RemoteEntry> entries = WebDavXmlParser.parseMultiStatus(
                new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), "/dav/music");

        assertEquals(2, entries.size());
        assertTrue(entries.get(0).directory());
        assertEquals("Albums", entries.get(0).name());

        assertFalse(entries.get(1).directory());
        assertEquals("Track 01.flac", entries.get(1).name());
        assertEquals("/dav/music/Track 01.flac", entries.get(1).path());
        assertEquals(40_960_000L, entries.get(1).contentLength());
        assertEquals("audio/flac", entries.get(1).contentType());
    }

    @Test
    void encodesUnicodeSpacesAndBracketsInWebDavPaths() throws Exception {
        java.net.URI base = java.net.URI.create("https://webdav.123pan.cn/webdav/Music/");
        java.net.URI encoded = WebDavClient.buildEncodedUri(
                base, "/webdav/Music/【FREE】lucky - FuGa pang.flac", false);
        assertEquals("https", encoded.getScheme());
        assertEquals("webdav.123pan.cn", encoded.getHost());
        assertTrue(encoded.toASCIIString().contains("%E3%80%90FREE%E3%80%91"));
        assertTrue(encoded.toASCIIString().contains("lucky%20-%20FuGa%20pang.flac"));
    }

    @Test
    void preservesPlusSignAndResolvesRelativeHrefs() {
        assertEquals(
                "/webdav/Music/Rock+Pop/1+1.flac",
                WebDavXmlParser.resolveAndDecodeHref("Rock+Pop/1+1.flac", "/webdav/Music"));
        assertEquals(
                "/webdav/Music/【FREE】lucky - FuGa pang.flac",
                WebDavXmlParser.resolveAndDecodeHref(
                        "/webdav/Music/%E3%80%90FREE%E3%80%91lucky%20-%20FuGa%20pang.flac",
                        "/webdav/Music"));
    }

    @Test
    void rejectsDtdEntitiesToPreventXxe() {
        String xxe = """
                <?xml version="1.0"?>
                <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
                <D:multistatus xmlns:D="DAV:"><D:response><D:href>&xxe;</D:href></D:response></D:multistatus>
                """;
        assertThrows(
                IOException.class,
                () -> WebDavXmlParser.parseMultiStatus(
                        new ByteArrayInputStream(xxe.getBytes(StandardCharsets.UTF_8)), "/"));
    }
}
