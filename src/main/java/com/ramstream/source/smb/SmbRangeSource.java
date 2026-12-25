package com.ramstream.source.smb;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.AudioSourceData.RangeSlice;
import com.ramstream.source.shared.SeekableAudioSource;
import java.io.IOException;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Objects;

/**
 * 基于 smbj File.read(buffer, fileOffset, ...) 的 SMB2/3 随机偏移读取音源。
 * 单曲播放期间复用同一个 SMB File 句柄，切歌/关闭时及时释放。
 */
public final class SmbRangeSource implements SeekableAudioSource {

    private static final byte[] EMPTY = new byte[0];

    private final String sourceId;
    private final String displayName;
    private final String contentType;
    private final long totalLength;
    private final File remoteFile;
    private volatile boolean closed;

    public SmbRangeSource(
            String sourceId, String displayName, String contentType, long totalLength, File remoteFile) {
        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("sourceId must not be blank");
        }
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("displayName must not be blank");
        }
        if (totalLength < 0) {
            throw new IllegalArgumentException("totalLength must be >= 0, got " + totalLength);
        }
        this.sourceId = sourceId;
        this.displayName = displayName;
        this.contentType = contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType;
        this.totalLength = totalLength;
        this.remoteFile = Objects.requireNonNull(remoteFile, "remoteFile must not be null");
    }

    static SmbRangeSource open(
            String sourceId,
            String displayName,
            String contentType,
            long totalLength,
            DiskShare share,
            String smbPath) {
        File file = share.openFile(
                smbPath,
                EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null);
        return new SmbRangeSource(sourceId, displayName, contentType, totalLength, file);
    }

    @Override
    public String sourceId() {
        return sourceId;
    }

    @Override
    public String displayName() {
        return displayName;
    }

    @Override
    public String contentType() {
        return contentType;
    }

    @Override
    public long length() {
        return totalLength;
    }

    @Override
    public boolean supportsRange() {
        return true;
    }

    @Override
    public synchronized RangeSlice readRange(ByteRange range) throws IOException {
        Objects.requireNonNull(range, "range must not be null");
        if (closed) {
            throw new IOException("SmbRangeSource is closed: " + sourceId);
        }
        if (range.offset() >= totalLength || range.length() == 0) {
            return new RangeSlice(range.offset(), EMPTY);
        }

        int expected = (int) Math.min(range.length(), totalLength - range.offset());
        byte[] buffer = new byte[expected];
        int totalRead = 0;
        while (totalRead < expected) {
            int n = remoteFile.read(buffer, range.offset() + totalRead, totalRead, expected - totalRead);
            if (n <= 0) {
                break;
            }
            totalRead += n;
        }
        if (totalRead == expected) {
            return new RangeSlice(range.offset(), buffer);
        }
        return new RangeSlice(range.offset(), Arrays.copyOf(buffer, totalRead));
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        remoteFile.close();
    }
}
