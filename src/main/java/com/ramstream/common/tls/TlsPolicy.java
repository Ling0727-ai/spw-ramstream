package com.ramstream.common.tls;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

/**
 * 按数据源独立的 TLS 证书校验策略。
 *
 * <p>安全原则：绝不全局关闭校验；默认始终为 STRICT。
 */
public sealed interface TlsPolicy
        permits TlsPolicy.Strict, TlsPolicy.CustomCa, TlsPolicy.CertPin, TlsPolicy.InsecureAllowSelfSigned {

    /**
     * 使用 JVM 默认信任库与严格域名校验（推荐默认值）。
     */
    record Strict() implements TlsPolicy {
    }

    /**
     * 仅信任指定 PEM 文件中的 CA/自签名证书，适用于家庭 NAS / 内网 WebDAV。
     */
    record CustomCa(Path pemCertificatePath) implements TlsPolicy {
        public CustomCa {
            Objects.requireNonNull(pemCertificatePath, "pemCertificatePath must not be null");
        }
    }

    /**
     * 仅信任叶子证书 SHA-256 指纹完全匹配的服务端，并校验有效期。
     */
    record CertPin(String sha256Hex) implements TlsPolicy {
        public CertPin {
            Objects.requireNonNull(sha256Hex, "sha256Hex must not be null");
            String normalized = normalizeHex(sha256Hex);
            if (normalized.length() != 64 || !isHex(normalized)) {
                throw new IllegalArgumentException(
                        "sha256Hex must be 64 hexadecimal characters (colons/spaces allowed)");
            }
            sha256Hex = normalized;
        }

        private static String normalizeHex(String raw) {
            return raw.replace(":", "").replace(" ", "").trim().toLowerCase(Locale.ROOT);
        }

        private static boolean isHex(String s) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
                if (!ok) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * 显式跳过该数据源的证书与主机名校验。
     * 仅应在用户明确知悉中间人风险且针对可信局域网 NAS 时启用。
     */
    record InsecureAllowSelfSigned() implements TlsPolicy {
    }

    static TlsPolicy strict() {
        return new Strict();
    }
}
