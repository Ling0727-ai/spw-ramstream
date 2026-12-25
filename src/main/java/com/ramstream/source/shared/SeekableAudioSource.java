package com.ramstream.source.shared;

import com.ramstream.source.shared.AudioSourceData.ByteRange;
import com.ramstream.source.shared.AudioSourceData.RangeSlice;
import java.io.Closeable;
import java.io.IOException;

/**
 * 可按字节区间随机读取的音源稳定契约。
 * 上层缓存、元信息解析与回环代理只依赖本接口，不直接耦合 HTTP/WebDAV/SMB 实现。
 */
public interface SeekableAudioSource extends Closeable {

    String sourceId();

    String displayName();

    String contentType();

    long length();

    boolean supportsRange();

    RangeSlice readRange(ByteRange range) throws IOException;

    @Override
    void close() throws IOException;
}
