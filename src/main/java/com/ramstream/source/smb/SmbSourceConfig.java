package com.ramstream.source.smb;

import java.util.Objects;

/**
 * SMB2/3 连接配置。凭据严禁直接写入日志。
 */
public record SmbSourceConfig(
        String id, String host, int port, String share, String domain, String username, String password) {

    public static final int DEFAULT_PORT = 445;

    public SmbSourceConfig {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("port must be in 1..65535, got " + port);
        }
        if (share == null || share.isBlank()) {
            throw new IllegalArgumentException("share must not be blank");
        }
        domain = domain == null ? "" : domain.trim();
        Objects.requireNonNull(username, "username must not be null");
        Objects.requireNonNull(password, "password must not be null");
    }

    public static SmbSourceConfig of(String id, String host, String share, String username, String password) {
        return new SmbSourceConfig(id, host, DEFAULT_PORT, share, "", username, password);
    }
}
