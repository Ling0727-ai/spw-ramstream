package com.ramstream.source.http;

import com.ramstream.common.tls.TlsContextFactory;
import com.ramstream.common.tls.TlsContextFactory.TlsClientConfig;
import com.ramstream.source.shared.RemoteSourceData.AuthConfig;
import com.ramstream.source.shared.RemoteSourceData.RemoteSourceConfig;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Objects;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/**
 * 按数据源配置构建隔离的 OkHttpClient（独立连接池与 TLS 策略，复用 Keep-Alive 连接）。
 */
public final class HttpClientFactory {

    private HttpClientFactory() {
    }

    public static OkHttpClient create(RemoteSourceConfig config) throws IOException {
        Objects.requireNonNull(config, "config must not be null");
        TlsClientConfig tlsConfig;
        try {
            tlsConfig = TlsContextFactory.create(config.tlsPolicy());
        } catch (GeneralSecurityException ex) {
            throw new IOException("Failed to initialize TLS context for source: " + config.id(), ex);
        }

        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(config.connectTimeout())
                .readTimeout(config.readTimeout())
                .followRedirects(true)
                .followSslRedirects(false)
                .sslSocketFactory(tlsConfig.sslContext().getSocketFactory(), tlsConfig.trustManager())
                .hostnameVerifier(tlsConfig.hostnameVerifier());

        String authHeader = resolveAuthorizationHeader(config.auth());
        if (authHeader != null) {
            builder.addInterceptor(chain -> {
                Request original = chain.request();
                if (original.header("Authorization") != null) {
                    return chain.proceed(original);
                }
                return chain.proceed(original.newBuilder().header("Authorization", authHeader).build());
            });
        }
        return builder.build();
    }

    private static String resolveAuthorizationHeader(AuthConfig auth) {
        return switch (auth) {
            case AuthConfig.None() -> null;
            case AuthConfig.Basic basic -> basic.toAuthorizationHeader();
            case AuthConfig.Bearer bearer -> bearer.toAuthorizationHeader();
        };
    }
}
