package com.ramstream.common.logging;

import java.util.regex.Pattern;

/**
 * 跨域日志脱敏器：屏蔽 URL 中的账号密码、查询参数敏感键与回环代理 Path Token。
 */
public final class SensitiveRedactor {

    private static final Pattern URL_USER_INFO = Pattern.compile("(https?|smb)://[^/@\\s]+@", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOOPBACK_TOKEN_PATH =
            Pattern.compile("(http://127\\.0\\.0\\.1:\\d+/)[0-9a-fA-F]{16,}(/)");
    private static final Pattern SENSITIVE_QUERY =
            Pattern.compile("([?&](?:token|key|sig|signature|password|passwd|auth)=)[^&\\s]+", Pattern.CASE_INSENSITIVE);

    private SensitiveRedactor() {
    }

    /**
     * 对可能包含凭据或回环 Token 的文本做脱敏处理。
     */
    public static String redact(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String result = URL_USER_INFO.matcher(raw).replaceAll("$1://***@");
        result = LOOPBACK_TOKEN_PATH.matcher(result).replaceAll("$1<redacted-token>$2");
        result = SENSITIVE_QUERY.matcher(result).replaceAll("$1***");
        return result;
    }
}
