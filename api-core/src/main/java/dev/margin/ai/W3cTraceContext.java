package dev.margin.ai;

import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record W3cTraceContext(String traceparent, String traceId) {

    private static final Pattern TRACEPARENT = Pattern.compile(
            "^00-([0-9a-fA-F]{32})-([0-9a-fA-F]{16})-([0-9a-fA-F]{2})$");

    public static W3cTraceContext from(String supplied) {
        if (supplied != null) {
            Matcher matcher = TRACEPARENT.matcher(supplied.trim());
            if (matcher.matches() && !isZero(matcher.group(1)) && !isZero(matcher.group(2))) {
                String traceId = matcher.group(1).toLowerCase(Locale.ROOT);
                return new W3cTraceContext(
                        "00-" + traceId + "-" + matcher.group(2).toLowerCase(Locale.ROOT)
                                + "-" + matcher.group(3).toLowerCase(Locale.ROOT),
                        traceId);
            }
        }

        String traceId = UUID.randomUUID().toString().replace("-", "");
        String spanId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        return new W3cTraceContext("00-" + traceId + "-" + spanId + "-01", traceId);
    }

    public static W3cTraceContext fromSpan(String traceId, String spanId, boolean sampled) {
        if (traceId == null || spanId == null || !traceId.matches("[0-9a-fA-F]{32}")
                || !spanId.matches("[0-9a-fA-F]{16}") || isZero(traceId) || isZero(spanId)) {
            return null;
        }
        String normalizedTraceId = traceId.toLowerCase(Locale.ROOT);
        String normalizedSpanId = spanId.toLowerCase(Locale.ROOT);
        return new W3cTraceContext(
                "00-" + normalizedTraceId + "-" + normalizedSpanId + (sampled ? "-01" : "-00"),
                normalizedTraceId);
    }

    private static boolean isZero(String value) {
        return value.chars().allMatch(character -> character == '0');
    }
}
