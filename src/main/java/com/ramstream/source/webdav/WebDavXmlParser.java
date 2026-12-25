package com.ramstream.source.webdav;

import com.ramstream.source.shared.RemoteSourceData.RemoteEntry;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * WebDAV 207 Multi-Status XML 响应解析器（严格禁用 XXE 与外部实体）。
 */
final class WebDavXmlParser {

    private static final String DAV_NAMESPACE = "DAV:";

    private WebDavXmlParser() {
    }

    static List<RemoteEntry> parseMultiStatus(InputStream xmlStream, String requestedPath) throws IOException {
        Document document = parseSecureXml(xmlStream);
        NodeList responses = document.getElementsByTagNameNS(DAV_NAMESPACE, "response");
        String normalizedRequested = normalizePath(requestedPath);

        List<RemoteEntry> results = new ArrayList<>();
        for (int i = 0; i < responses.getLength(); i++) {
            if (!(responses.item(i) instanceof Element responseElem)) {
                continue;
            }
            String href = childText(responseElem, "href");
            if (href == null || href.isBlank()) {
                continue;
            }
            String decodedPath = resolveAndDecodeHref(href, normalizedRequested);
            String normalizedEntry = normalizePath(decodedPath);
            if (normalizedEntry.equals(normalizedRequested)) {
                // 跳过目录本身
                continue;
            }

            boolean isDirectory = hasCollectionResourceType(responseElem);
            String name = extractDisplayName(responseElem, decodedPath);
            long contentLength = isDirectory ? 0L : parseLongOrDefault(childText(responseElem, "getcontentlength"), -1L);
            String contentType = childText(responseElem, "getcontenttype");
            String finalPath = isDirectory && !decodedPath.endsWith("/") ? decodedPath + "/" : decodedPath;
            results.add(new RemoteEntry(name, finalPath, isDirectory, contentLength, contentType));
        }
        return results;
    }

    private static Document parseSecureXml(InputStream xmlStream) throws IOException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        try {
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(xmlStream);
        } catch (ParserConfigurationException | SAXException ex) {
            throw new IOException("Invalid WebDAV PROPFIND XML response", ex);
        }
    }

    private static boolean hasCollectionResourceType(Element responseElem) {
        NodeList collections = responseElem.getElementsByTagNameNS(DAV_NAMESPACE, "collection");
        return collections.getLength() > 0;
    }

    private static String extractDisplayName(Element responseElem, String decodedPath) {
        String displayName = childText(responseElem, "displayname");
        if (displayName != null && !displayName.isBlank()) {
            return displayName.trim();
        }
        String trimmed = decodedPath;
        while (trimmed.endsWith("/") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        int lastSlash = trimmed.lastIndexOf('/');
        return lastSlash >= 0 ? trimmed.substring(lastSlash + 1) : trimmed;
    }

    private static String childText(Element parent, String localName) {
        NodeList list = parent.getElementsByTagNameNS(DAV_NAMESPACE, localName);
        if (list.getLength() == 0) {
            return null;
        }
        return list.item(0).getTextContent();
    }

    /**
     * 按 RFC 3986 / RFC 4918 解析绝对或相对 href 并解码百分号序列。
     * 注意：绝不使用 URLDecoder.decode，避免把路径中的合法 '+' 误转成空格。
     */
    static String resolveAndDecodeHref(String href, String normalizedRequestedPath) {
        String raw = href.trim();
        String path;
        int schemeIdx = raw.indexOf("://");
        if (schemeIdx >= 0) {
            int firstSlash = raw.indexOf('/', schemeIdx + 3);
            path = firstSlash >= 0 ? raw.substring(firstSlash) : "/";
        } else if (raw.startsWith("/")) {
            path = raw;
        } else {
            String baseDir = normalizedRequestedPath.endsWith("/")
                    ? normalizedRequestedPath
                    : normalizedRequestedPath + "/";
            path = baseDir + raw;
        }
        try {
            // URI.getPath() 会严格按 RFC 3986 解码 %XX，且保留 '+' 原样不变
            URI parsed = new URI(path);
            String decoded = parsed.getPath();
            return decoded == null || decoded.isEmpty() ? "/" : decoded;
        } catch (URISyntaxException ex) {
            return percentDecodePreservingPlus(path);
        }
    }

    private static String percentDecodePreservingPlus(String encoded) {
        byte[] out = new byte[encoded.length()];
        int outLen = 0;
        for (int i = 0; i < encoded.length(); i++) {
            char c = encoded.charAt(i);
            if (c == '%' && i + 2 < encoded.length()) {
                int hi = Character.digit(encoded.charAt(i + 1), 16);
                int lo = Character.digit(encoded.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out[outLen++] = (byte) ((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            byte[] charBytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            if (outLen + charBytes.length > out.length) {
                byte[] grown = new byte[Math.max(out.length * 2, outLen + charBytes.length)];
                System.arraycopy(out, 0, grown, 0, outLen);
                out = grown;
            }
            System.arraycopy(charBytes, 0, out, outLen, charBytes.length);
            outLen += charBytes.length;
        }
        return new String(out, 0, outLen, StandardCharsets.UTF_8);
    }

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return "/";
        }
        String result = path.startsWith("/") ? path : "/" + path;
        while (result.length() > 1 && result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static long parseLongOrDefault(String raw, long defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }
}
