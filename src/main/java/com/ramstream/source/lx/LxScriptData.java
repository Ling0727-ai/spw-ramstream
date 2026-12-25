package com.ramstream.source.lx;

import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LX 自定义音源脚本元信息模型。
 */
public final class LxScriptData {

    private static final Pattern NAME_TAG = Pattern.compile("@name\\s+(.+)");
    private static final Pattern VERSION_TAG = Pattern.compile("@version\\s+(.+)");
    private static final Pattern DESC_TAG = Pattern.compile("@description\\s+(.+)");

    private LxScriptData() {
    }

    public record LxScriptEntry(
            String id,
            String name,
            String version,
            String description,
            String storedFileName,
            String sourceUrl) {

        public LxScriptEntry(
                String id, String name, String version, String description, String storedFileName) {
            this(id, name, version, description, storedFileName, "");
        }

        public LxScriptEntry {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("id must not be blank");
            }
            name = name == null || name.isBlank() ? id : name.trim();
            version = version == null ? "" : version.trim();
            description = description == null ? "" : description.trim();
            if (storedFileName == null || storedFileName.isBlank()) {
                throw new IllegalArgumentException("storedFileName must not be blank");
            }
            sourceUrl = sourceUrl == null ? "" : sourceUrl.trim();
        }
    }

    public static LxScriptEntry parseMetadata(String id, Path filePath, String scriptContent) {
        Objects.requireNonNull(filePath, "filePath must not be null");
        return parseMetadata(id, filePath.getFileName().toString(), scriptContent, "");
    }

    public static LxScriptEntry parseMetadata(String id, String fallbackName, String scriptContent, String sourceUrl) {
        String header = scriptContent == null ? "" : scriptContent.substring(0, Math.min(scriptContent.length(), 4096));
        String name = matchFirst(NAME_TAG, header, fallbackName);
        String version = matchFirst(VERSION_TAG, header, "1.0.0");
        String description = matchFirst(DESC_TAG, header, "");
        return new LxScriptEntry(id, name, version, description, fallbackName, sourceUrl);
    }

    private static String matchFirst(Pattern pattern, String text, String fallback) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1).trim() : fallback;
    }
}
