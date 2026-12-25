package com.ramstream.common.tls;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Objects;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * 根据按数据源配置的 TlsPolicy 构建隔离的 SSLContext 与 HostnameVerifier。
 * 绝不修改 JVM 全局默认 SSLContext。
 */
public final class TlsContextFactory {

    private static final HexFormat HEX = HexFormat.of();

    private TlsContextFactory() {
    }

    public record TlsClientConfig(
            SSLContext sslContext, X509TrustManager trustManager, HostnameVerifier hostnameVerifier) {
        public TlsClientConfig {
            Objects.requireNonNull(sslContext, "sslContext must not be null");
            Objects.requireNonNull(trustManager, "trustManager must not be null");
            Objects.requireNonNull(hostnameVerifier, "hostnameVerifier must not be null");
        }
    }

    public static TlsClientConfig create(TlsPolicy policy) throws IOException, GeneralSecurityException {
        Objects.requireNonNull(policy, "policy must not be null");
        return switch (policy) {
            case TlsPolicy.Strict() -> createStrict();
            case TlsPolicy.CustomCa(Path pemPath) -> createCustomCa(pemPath);
            case TlsPolicy.CertPin(String sha256Hex) -> createCertPin(sha256Hex);
            case TlsPolicy.InsecureAllowSelfSigned() -> createInsecure();
        };
    }

    private static TlsClientConfig createStrict() throws GeneralSecurityException {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);
        X509TrustManager trustManager = findX509TrustManager(tmf.getTrustManagers());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {trustManager}, null);
        return new TlsClientConfig(context, trustManager, HttpsURLConnection.getDefaultHostnameVerifier());
    }

    private static TlsClientConfig createCustomCa(Path pemPath) throws IOException, GeneralSecurityException {
        if (!Files.isRegularFile(pemPath)) {
            throw new IOException("Custom CA PEM file does not exist: " + pemPath);
        }
        CertificateFactory certFactory = CertificateFactory.getInstance("X.509");
        KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
        keyStore.load(null, null);

        try (InputStream in = Files.newInputStream(pemPath)) {
            Collection<? extends Certificate> certs = certFactory.generateCertificates(in);
            if (certs.isEmpty()) {
                throw new IOException("No X.509 certificates found in PEM file: " + pemPath);
            }
            int idx = 0;
            for (Certificate cert : certs) {
                keyStore.setCertificateEntry("custom-ca-" + idx++, cert);
            }
        }

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(keyStore);
        X509TrustManager trustManager = findX509TrustManager(tmf.getTrustManagers());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {trustManager}, new SecureRandom());
        return new TlsClientConfig(context, trustManager, HttpsURLConnection.getDefaultHostnameVerifier());
    }

    private static TlsClientConfig createCertPin(String expectedSha256Hex) throws GeneralSecurityException {
        byte[] expectedBytes = HEX.parseHex(expectedSha256Hex);
        X509TrustManager pinTrustManager = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Client authentication is not supported");
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) {
                    throw new CertificateException("Empty server certificate chain");
                }
                X509Certificate leaf = chain[0];
                leaf.checkValidity();
                byte[] actualDigest;
                try {
                    actualDigest = MessageDigest.getInstance("SHA-256").digest(leaf.getEncoded());
                } catch (GeneralSecurityException ex) {
                    throw new CertificateException("Failed to compute certificate SHA-256 fingerprint", ex);
                }
                if (!MessageDigest.isEqual(expectedBytes, actualDigest)) {
                    throw new CertificateException("Server certificate SHA-256 pin mismatch");
                }
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };

        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {pinTrustManager}, new SecureRandom());
        // 钉扎模式已由密码学指纹强绑定服务端叶子证书，允许内网 IP/自签名 CN 不一致
        HostnameVerifier pinnedVerifier = (hostname, session) -> true;
        return new TlsClientConfig(context, pinTrustManager, pinnedVerifier);
    }

    private static TlsClientConfig createInsecure() throws GeneralSecurityException {
        X509TrustManager trustAllManager = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };

        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {trustAllManager}, new SecureRandom());
        HostnameVerifier allowAllHostname = (hostname, session) -> true;
        return new TlsClientConfig(context, trustAllManager, allowAllHostname);
    }

    private static X509TrustManager findX509TrustManager(TrustManager[] managers) throws GeneralSecurityException {
        for (TrustManager manager : managers) {
            if (manager instanceof X509TrustManager x509) {
                return x509;
            }
        }
        throw new GeneralSecurityException("No X509TrustManager available");
    }
}
