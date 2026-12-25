package com.ramstream.common.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 远程数据源配置模板写出工具。
 * 因为 SPW preference_config.json 目前仅支持 switch/list/slider 控件，
 * 后续 WebDAV/SMB 服务器地址与凭据建议独立存于插件数据目录的 sources.json 中。
 */
public final class SourceConfigTemplate {

    public static final String TEMPLATE_FILE_NAME = "sources.example.json";

    private static final String TEMPLATE_JSON = """
            {
              "sources": [
                {
                  "id": "home-webdav",
                  "type": "webdav",
                  "url": "https://nas.local:5006/music/",
                  "username": "",
                  "password": "",
                  "tls_policy": "strict"
                },
                {
                  "id": "home-smb",
                  "type": "smb",
                  "host": "192.168.1.10",
                  "port": 445,
                  "share": "Music",
                  "domain": "",
                  "username": "",
                  "password": ""
                }
              ]
            }
            """;

    private SourceConfigTemplate() {
    }

    /**
     * 若模板文件尚不存在，则写出不含真实凭据的示例配置（不会覆盖用户已修改文件）。
     */
    public static Path ensureTemplateExists(Path dataDirectory) throws IOException {
        Files.createDirectories(dataDirectory);
        Path target = dataDirectory.resolve(TEMPLATE_FILE_NAME);
        if (!Files.exists(target)) {
            Files.writeString(target, TEMPLATE_JSON, StandardCharsets.UTF_8);
        }
        return target;
    }
}
