package com.ramstream.source.smb;

import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.ramstream.source.shared.RemoteSourceData.RemoteEntry;
import com.ramstream.source.shared.SeekableAudioSource;
import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * SMB2/3 会话管理：复用 Connection / Session / DiskShare，支持懒加载目录浏览与随机读打开。
 */
public final class SmbClientSession implements Closeable {

    private final SmbSourceConfig config;
    private final SMBClient client;
    private Connection connection;
    private Session session;
    private DiskShare share;
    private boolean closed;

    public SmbClientSession(SmbSourceConfig config) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.client = new SMBClient();
    }

    public synchronized List<RemoteEntry> listDirectory(String relativePath) throws IOException {
        DiskShare activeShare = ensureConnected();
        String smbDir = normalizeSmbPath(relativePath);
        List<RemoteEntry> entries = new ArrayList<>();
        for (FileIdBothDirectoryInformation info : activeShare.list(smbDir)) {
            String name = info.getFileName();
            if (".".equals(name) || "..".equals(name)) {
                continue;
            }
            boolean isDir = (info.getFileAttributes() & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
            String childPath = smbDir.isEmpty() ? name : smbDir + "\\" + name;
            long size = isDir ? 0L : info.getEndOfFile();
            entries.add(new RemoteEntry(name, childPath, isDir, size, isDir ? "inode/directory" : guessMime(name)));
        }
        return entries;
    }

    public synchronized SeekableAudioSource openAudio(RemoteEntry entry) throws IOException {
        Objects.requireNonNull(entry, "entry must not be null");
        if (entry.directory()) {
            throw new IllegalArgumentException("Cannot open SMB directory as audio source: " + entry.name());
        }
        DiskShare activeShare = ensureConnected();
        String smbPath = normalizeSmbPath(entry.path());
        long length = entry.contentLength() >= 0
                ? entry.contentLength()
                : activeShare.getFileInformation(smbPath).getStandardInformation().getEndOfFile();
        String sourceId = config.id() + ":" + smbPath;
        return SmbRangeSource.open(sourceId, entry.name(), entry.contentType(), length, activeShare, smbPath);
    }

    private DiskShare ensureConnected() throws IOException {
        if (closed) {
            throw new IOException("SmbClientSession is closed: " + config.id());
        }
        if (share != null && share.isConnected() && connection != null && connection.isConnected()) {
            return share;
        }
        closeQuietly();
        connection = client.connect(config.host(), config.port());
        AuthenticationContext auth = new AuthenticationContext(
                config.username(), config.password().toCharArray(), config.domain());
        session = connection.authenticate(auth);
        share = (DiskShare) session.connectShare(config.share());
        return share;
    }

    private static String normalizeSmbPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank() || "/".equals(rawPath) || "\\".equals(rawPath)) {
            return "";
        }
        String normalized = rawPath.replace('/', '\\');
        while (normalized.startsWith("\\")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("\\")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static String guessMime(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".flac")) {
            return "audio/flac";
        }
        if (lower.endsWith(".wav")) {
            return "audio/wav";
        }
        if (lower.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (lower.endsWith(".m4a") || lower.endsWith(".mp4")) {
            return "audio/mp4";
        }
        if (lower.endsWith(".ogg") || lower.endsWith(".opus")) {
            return "audio/ogg";
        }
        return "application/octet-stream";
    }

    private void closeQuietly() {
        try {
            if (share != null) {
                share.close();
            }
        } catch (IOException ignored) {
        }
        share = null;
        try {
            if (session != null) {
                session.close();
            }
        } catch (IOException ignored) {
        }
        session = null;
        try {
            if (connection != null) {
                connection.close();
            }
        } catch (IOException ignored) {
        }
        connection = null;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        closeQuietly();
        client.close();
    }
}
