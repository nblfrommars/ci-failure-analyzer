package com.nbl.cfa.worker;

import java.util.regex.Pattern;

/**
 * Làm sạch log GitHub Actions: bỏ mã màu ANSI, tiền tố timestamp, ký tự NUL, chuẩn hoá xuống dòng.
 */
public final class LogCleaner {

    private static final Pattern ANSI = Pattern.compile("\\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern TIMESTAMP =
            Pattern.compile("(?m)^\\uFEFF?\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d+Z ");
    private static final int MAX_CHARS = 20_000;
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "(?s)-----BEGIN [^\\n]*PRIVATE KEY-----.*?(?:-----END [^\\n]*PRIVATE KEY-----|\\z)");
    private static final Pattern PRIVATE_LOG_LINE = Pattern.compile(
            "(?im)^.*(?:authorization|cookie|password|passwd|secret|api[-_ ]?key|token|private[-_ ]?key)"
            + "\\s*[\"']?\\s*[:=].*$");
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)(?:gh[pousr]_|github_pat_|sk-|AIza|AKIA)[a-z0-9_-]{12,}|[0-9]{7,12}:[a-z0-9_-]{30,}"
            + "|[a-z][a-z0-9+.-]*://[^/\\s@]+:[^/\\s@]+@");

    private LogCleaner() {
    }

    /** Làm sạch nhưng không cắt bớt, để các bước sau còn thấy đủ các mốc ##[group] / ##[error]. */
    public static String normalize(String raw) {
        String s = raw.replace("\u0000", "").replace("\r\n", "\n");
        s = ANSI.matcher(s).replaceAll("");
        s = TIMESTAMP.matcher(s).replaceAll("");
        return s.strip();
    }

    /** Chỉ giữ phần cuối nếu quá dài (lỗi thường nằm ở cuối). */
    public static String truncateTail(String s, int maxChars) {
        if (s.length() <= maxChars) {
            return s;
        }
        return "...[đã cắt bớt phần đầu log]...\n" + s.substring(s.length() - maxChars);
    }

    public static String redactSensitive(String raw) {
        String cleaned = normalize(raw).replace('\r', '\n');
        cleaned = PRIVATE_KEY.matcher(cleaned).replaceAll("[redacted]");
        cleaned = PRIVATE_LOG_LINE.matcher(cleaned).replaceAll("[redacted]");
        return CREDENTIAL.matcher(cleaned).replaceAll("[redacted]");
    }

    public static String truncateCharacters(String text, int limit) {
        return text.codePointCount(0, text.length()) <= limit
                ? text : text.substring(0, text.offsetByCodePoints(0, limit));
    }

    public static String clean(String raw) {
        return truncateTail(normalize(raw), MAX_CHARS);
    }
}
