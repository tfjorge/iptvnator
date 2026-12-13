package org.tvshell.iptvnator.backend;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.io.SequenceInputStream;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

/**
 * Full Xtream catalogs go to disk first. One that fits the in-memory cap is answered as before;
 * a larger one is served from its file, so its size does not depend on the Java heap. The caps
 * the WebView can take are what {@link #MAX_BYTES} stands for.
 */
final class CatalogSpool {

    static final long MAX_BYTES = 192L * 1024 * 1024;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** {@code {"action":...,"payload":<file>}}, read once; closing the stream removes the file. */
    static final class Body {
        private final byte[] prefix;
        private final File payload;
        private static final byte[] SUFFIX = {'}'};

        private Body(byte[] prefix, File payload) {
            this.prefix = prefix;
            this.payload = payload;
        }

        long length() {
            return prefix.length + payload.length() + SUFFIX.length;
        }

        InputStream open() {
            InputStream file;
            try {
                file = new FilterInputStream(new FileInputStream(payload)) {
                    @Override public void close() throws IOException {
                        try {
                            super.close();
                        } finally {
                            payload.delete();
                        }
                    }
                };
            } catch (IOException e) {
                throw new IllegalStateException("The downloaded catalog is gone", e);
            }
            return new SequenceInputStream(Collections.enumeration(Arrays.asList(
                new ByteArrayInputStream(prefix), file, new ByteArrayInputStream(SUFFIX))));
        }
    }

    /** Exactly one of the two is set. */
    static final class Answer {
        final HttpFetcher.Result result;
        final Body streamed;

        private Answer(HttpFetcher.Result result, Body streamed) {
            this.result = result;
            this.streamed = streamed;
        }
    }

    private final HttpFetcher fetcher;
    private final File directory;
    private final long memoryLimit;
    private final long diskLimit;

    CatalogSpool(HttpFetcher fetcher, File directory, long memoryLimit, long diskLimit) {
        this.fetcher = fetcher;
        this.directory = directory;
        this.memoryLimit = memoryLimit;
        this.diskLimit = diskLimit;
        // Left over from a process that was killed while answering.
        File[] leftovers = directory.listFiles();
        if (leftovers != null) for (File leftover : leftovers) leftover.delete();
    }

    static boolean isFullCatalog(Map<String, String> params) {
        String action = params.get("action");
        return !params.containsKey("category_id")
            && ("get_live_streams".equals(action) || "get_vod_streams".equals(action) || "get_series".equals(action));
    }

    Answer fetch(String action, String url, Map<String, String> headers, int timeoutMs) throws ProviderException {
        HttpFetcher.Download download = fetcher.download(url, headers, timeoutMs, directory, diskLimit);
        File repaired = null;
        try {
            Charset charset = HttpFetcher.charsetOf(download.contentType);
            if (download.file.length() <= memoryLimit) {
                String body;
                try (InputStream in = new FileInputStream(download.file)) {
                    body = new String(HttpFetcher.readAll(in, download.file.length(), memoryLimit), charset);
                }
                return new Answer(new HttpFetcher.Result(200, body, download.contentType), null);
            }
            if (!charset.equals(UTF8)) throw HttpFetcher.tooLarge();
            repaired = File.createTempFile("catalog", ".json", directory);
            if (!repair(download.file, repaired)) throw HttpFetcher.tooLarge();
            byte[] prefix = ("{\"action\":" + Json.write(action) + ",\"payload\":").getBytes(UTF8);
            Body body = new Body(prefix, repaired);
            repaired = null;
            return new Answer(null, body);
        } catch (IOException e) {
            throw HttpFetcher.mapNetworkError(e);
        } finally {
            download.file.delete();
            if (repaired != null) repaired.delete();
        }
    }

    /**
     * Copies a JSON array or object, making the slips the in-memory path forgives valid for the
     * browser's JSON.parse: raw control characters and unknown escapes inside strings. Returns
     * false for anything else: another kind of document, or one cut short.
     */
    private static boolean repair(File source, File target) throws IOException {
        try (PushbackInputStream in = new PushbackInputStream(new BufferedInputStream(new FileInputStream(source)), 5);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(target))) {
            int b = in.read();
            if (b == 0xEF) {
                if (in.read() != 0xBB || in.read() != 0xBF) return false;
                b = in.read();
            }
            while (isSpace(b)) b = in.read();
            if (b != '[' && b != '{') return false;
            int depth = 0;
            boolean inString = false;
            boolean closed = false;
            for (; b != -1; b = in.read()) {
                if (inString) {
                    if (b == '\\') {
                        copyEscape(in, out);
                        continue;
                    }
                    if (b < 0x20) {
                        out.write(String.format("\\u%04x", b).getBytes(UTF8));
                        continue;
                    }
                    if (b == '"') inString = false;
                } else if (closed) {
                    if (!isSpace(b)) return false;
                    continue;
                } else if (b == '"') {
                    inString = true;
                } else if (b == '[' || b == '{') {
                    depth++;
                } else if (b == ']' || b == '}') {
                    closed = --depth == 0;
                }
                out.write(b);
            }
            return closed;
        }
    }

    /** The backslash has been read. */
    private static void copyEscape(PushbackInputStream in, OutputStream out) throws IOException {
        int next = in.read();
        boolean valid = next != -1 && "\"\\/bfnrt".indexOf(next) >= 0;
        if (next == 'u') {
            byte[] digits = new byte[4];
            int length = 0;
            for (int read; length < 4 && (read = in.read(digits, length, 4 - length)) != -1; ) length += read;
            valid = length == 4;
            for (int i = 0; i < length; i++) valid &= Character.digit((char) digits[i], 16) >= 0;
            in.unread(digits, 0, length);
        }
        out.write('\\');
        if (valid) {
            out.write(next);
        } else {
            // Not an escape: the backslash is text, and what follows is read again.
            out.write('\\');
            if (next != -1) in.unread(next);
        }
    }

    private static boolean isSpace(int b) {
        return b == ' ' || b == '\t' || b == '\r' || b == '\n';
    }
}
