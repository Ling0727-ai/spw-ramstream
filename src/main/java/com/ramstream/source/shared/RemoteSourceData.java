package com.ramstream.source.shared;

import com.ramstream.common.tls.TlsPolicy;
import java.net.URI;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;

/**
 * 远程音源配置与目录项模型（供 HTTP / WebDAV / SMB 复用）。
 */
public final class RemoteSourceData {

    private RemoteSourceData() {
    }

    /**
     * 远程认证配置。凭据严禁直接写入日志。
     */
    public sealed interface AuthConfig permits AuthConfig.None, AuthConfig.Basic, AuthConfig.Bearer {

        record None() implements AuthConfig {
        }

        record Basic(String username, String password) implements AuthConfig {
            public Basic {
                if (username == null || username.isEmpty()) {
                    throw new IllegalArgumentException("username must not be empty");
                }
                Objects.requireNonNull(password, "password must not be null");
            }

            public String toAuthorizationHeader() {
                String credentials = username + ":" + password;
                return "Basic " + Base64.getEncoder().encodeToString(
                        credentials.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        }

        record Bearer(String token) implements AuthConfig {
            public Bearer {
                if (token == null || token.isBlank()) {
                    throw new IllegalArgumentException("token must not be blank");
                }
            }

            public String toAuthorizationHeader() {
                return "Bearer " + token;
            }
        }

        static AuthConfig none() {
            return new None();
        }
    }

    /**
     * 单个远程服务连接配置（独立持有 TLS 策略与超时）。
     */
    public record RemoteSourceConfig(
            String id,
            URI baseUri,
            AuthConfig auth,
            TlsPolicy tlsPolicy,
            Duration connectTimeout,
            Duration readTimeout) {

        public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
        public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(30);

        public RemoteSourceConfig {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("id must not be blank");
            }
            Objects.requireNonNull(baseUri, "baseUri must not be null");
            Objects.requireNonNull(auth, "auth must not be null");
            Objects.requireNonNull(tlsPolicy, "tlsPolicy must not be null");
            Objects.requireNonNull(connectTimeout, "connectTimeout must not be null");
            Objects.requireNonNull(readTimeout, "readTimeout must not be null");
        }

        public static RemoteSourceConfig forUrl(String id, URI baseUri) {
            return new RemoteSourceConfig(
                    id,
                    baseUri,
                    AuthConfig.none(),
                    TlsPolicy.strict(),
                    DEFAULT_CONNECT_TIMEOUT,
                    DEFAULT_READ_TIMEOUT);
        }
    }

    /**
     * 懒加载目录浏览返回的条目（不触发音频内容下载）。
     */
    public record RemoteEntry(
            String name, String path, boolean directory, long contentLength, String contentType) {
        public RemoteEntry {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("name must not be blank");
            }
            Objects.requireNonNull(path, "path must not be null");
            if (contentLength < -1L) {
                throw new IllegalArgumentException("contentLength must be >= -1, got " + contentLength);
            }
            contentType = contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType;
        }
    }
}
