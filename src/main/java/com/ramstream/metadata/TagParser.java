package com.ramstream.metadata;

import com.ramstream.metadata.TagData.AudioMetadata;
import com.ramstream.source.shared.SeekableAudioSource;

/**
 * 轻量元信息解析契约（绝不触发整文件下载）。
 */
public interface TagParser {

    AudioMetadata parse(SeekableAudioSource source);
}
