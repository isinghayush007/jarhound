package io.github.isinghayush007.jarhound.host;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Reads protocol lines with a hard byte limit so a hostile line cannot grow memory without bound. */
final class BoundedLineReader {

    static final int MAX_LINE_BYTES = 4 * 1024 * 1024;

    record Line(byte[] bytes, boolean oversized) {
    }

    private final InputStream in;
    private final byte[] buffer = new byte[65536];
    private int position;
    private int limit;
    private boolean eof;

    BoundedLineReader(InputStream in) {
        this.in = in;
    }

    // Reads one line without its newline, skipping the rest of a line over MAX_LINE_BYTES without keeping it.
    Line readLine() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean oversized = false;
        while (true) {
            if (position >= limit) {
                if (eof) {
                    break;
                }
                limit = in.read(buffer);
                position = 0;
                if (limit <= 0) {
                    eof = true;
                    break;
                }
            }
            while (position < limit && buffer[position] != '\n') {
                if (out.size() < MAX_LINE_BYTES) {
                    out.write(buffer[position]);
                } else {
                    oversized = true;
                }
                position++;
            }
            if (position < limit) {
                position++;
                if (oversized) {
                    return new Line(null, true);
                }
                return new Line(out.toByteArray(), false);
            }
        }
        if (out.size() == 0 && !oversized) {
            return null;
        }
        return new Line(oversized ? null : out.toByteArray(), oversized);
    }
}
