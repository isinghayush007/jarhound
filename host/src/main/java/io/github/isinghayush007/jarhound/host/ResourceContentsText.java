package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.McpSchema.BlobResourceContents;
import io.modelcontextprotocol.modern.McpSchema.ResourceContents;
import io.modelcontextprotocol.modern.McpSchema.TextResourceContents;
import java.util.Locale;

/** One resource's contents prepared for the LLM: its text, or the facts of binary or unknown content. */
final class ResourceContentsText {

    enum Kind {
        TEXT,
        BINARY,
        UNKNOWN
    }

    record Value(String uri, String mimeType, Kind kind, String text, long bytes) {

        String attachmentBody() {
            return switch (kind) {
                case TEXT -> ToolCalls.limitText(text);
                case BINARY -> "[binary content left out: " + mimeType + ", "
                        + String.format(Locale.ROOT, "%,d", bytes) + " bytes]";
                case UNKNOWN -> "[resource content left out]";
            };
        }

        String toolResult() {
            return switch (kind) {
                case TEXT -> "[resource " + uri + ", " + mimeType + "]\n" + text;
                case BINARY -> "[binary resource left out: " + uri + ", " + mimeType + "]";
                case UNKNOWN -> "[resource content left out]";
            };
        }
    }

    private ResourceContentsText() {
    }

    static Value of(ResourceContents item, String fallbackUri) {
        String uri = item.uri() == null || item.uri().isBlank() ? fallbackUri : item.uri();
        if (uri == null || uri.isBlank()) {
            uri = "(embedded)";
        }
        if (item instanceof TextResourceContents text) {
            return new Value(
                    uri,
                    mimeType(item, "text/plain"),
                    Kind.TEXT,
                    text.text() == null ? "" : text.text(),
                    0);
        }
        if (item instanceof BlobResourceContents blob) {
            String data = blob.blob() == null ? "" : blob.blob();
            return new Value(
                    uri,
                    mimeType(item, "application/octet-stream"),
                    Kind.BINARY,
                    null,
                    decodedBytes(data));
        }
        return new Value(uri, mimeType(item, "application/octet-stream"), Kind.UNKNOWN, null, 0);
    }

    private static String mimeType(ResourceContents item, String fallback) {
        return item.mimeType() == null || item.mimeType().isBlank() ? fallback : item.mimeType();
    }

    private static long decodedBytes(String base64) {
        int length = base64.length();
        int padding = 0;
        if (length > 0 && base64.charAt(length - 1) == '=') {
            padding++;
        }
        if (length > 1 && base64.charAt(length - 2) == '=') {
            padding++;
        }
        return Math.max(0, (long) length * 3 / 4 - padding);
    }
}
