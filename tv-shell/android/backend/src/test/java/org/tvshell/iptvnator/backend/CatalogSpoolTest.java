package org.tvshell.iptvnator.backend;

import static org.tvshell.iptvnator.backend.TestMain.assertEquals;
import static org.tvshell.iptvnator.backend.TestMain.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/** Full catalogs are written to disk and served from the file. Synthetic data only. */
public class CatalogSpoolTest {

    /** Answers every request with the same bytes, through the real download code. */
    static final class BytesFetcher extends HttpFetcher {
        byte[] body = new byte[0];
        String encoding;
        long declared = -1;

        @Override
        protected ProviderResponse openResponse(URL url, Map<String, String> headers, int timeoutMs, Cancellation cancellation) {
            return new ProviderResponse() {
                @Override public int status() { return 200; }
                @Override public String message() { return "OK"; }
                @Override public String header(String name) {
                    if (name.equals("Content-Type")) return "application/json";
                    return name.equals("Content-Encoding") ? encoding : null;
                }
                @Override public long contentLength() { return declared; }
                @Override public InputStream body() { return new ByteArrayInputStream(body); }
                @Override public void close() {}
            };
        }
    }

    private static final int MEMORY_LIMIT = 64;
    private static final int DISK_LIMIT = 4096;

    private BytesFetcher fetcher;
    private File directory;

    private WebBackend.Response catalog(String action) throws IOException {
        directory = Files.createTempDirectory("catalog-spool").toFile();
        directory.deleteOnExit();
        WebBackend backend = new WebBackend(fetcher, "/api", directory, MEMORY_LIMIT, DISK_LIMIT);
        String id = WebBackendTest.register(backend, "http://xc.example:8080");
        return backend.handle("GET", "/xtream",
            WebBackendTest.query("targetId", id, "username", "u", "password", "p", "action", action), null);
    }

    private static String text(WebBackend.Response response) throws IOException {
        long length = response.bodyLength();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = response.openBody()) {
            byte[] buffer = new byte[37];
            for (int read; (read = in.read(buffer)) != -1; ) out.write(buffer, 0, read);
        }
        assertEquals("length matches the body", length, (long) out.size());
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String rows() {
        StringBuilder rows = new StringBuilder("[");
        for (int i = 0; i < 20; i++) rows.append(i == 0 ? "" : ",").append("{\"stream_id\":").append(i).append(",\"name\":\"Película ").append(i).append("\"}");
        return rows.append(']').toString();
    }

    private void assertNoFilesLeft() {
        String[] left = directory.list();
        assertEquals("spool directory emptied", 0, left == null ? 0 : left.length);
    }

    public void testLargeCatalogIsServedFromDiskVerbatim() throws IOException {
        fetcher = new BytesFetcher();
        for (String action : new String[] {"get_vod_streams", "get_series", "get_live_streams"}) {
            fetcher.body = rows().getBytes(StandardCharsets.UTF_8);
            fetcher.declared = fetcher.body.length;
            WebBackend.Response response = catalog(action);
            assertEquals("envelope", "{\"action\":\"" + action + "\",\"payload\":" + rows() + "}", text(response));
            assertNoFilesLeft();
        }
    }

    public void testLargeGzipCatalogWithByteOrderMark() throws IOException {
        fetcher = new BytesFetcher();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(("﻿  " + rows()).getBytes(StandardCharsets.UTF_8));
        }
        fetcher.body = out.toByteArray();
        fetcher.encoding = "gzip";
        assertEquals("decoded without the mark",
            "{\"action\":\"get_vod_streams\",\"payload\":" + rows() + "}", text(catalog("get_vod_streams")));
        assertNoFilesLeft();
    }

    @SuppressWarnings("unchecked")
    public void testLargeSloppyCatalogStaysParseable() throws IOException {
        fetcher = new BytesFetcher();
        String sloppy = "[{\"name\":\"tab\there\",\"plot\":\"line\nbreak, it\\'s \\uZZ \\u00e9 \\\"quoted\\\" \\\\\"}\n]";
        String padded = sloppy.substring(0, sloppy.length() - 1) + ",{\"name\":\"" + "x".repeat(MEMORY_LIMIT) + "\"}]";
        fetcher.body = padded.getBytes(StandardCharsets.UTF_8);
        String text = text(catalog("get_vod_streams"));
        Map<String, Object> out = (Map<String, Object>) Json.parse(text);
        Map<String, Object> first = (Map<String, Object>) ((List<Object>) out.get("payload")).get(0);
        assertEquals("raw tab escaped", "tab\there", first.get("name"));
        assertEquals("bad escapes kept as text", "line\nbreak, it\\'s \\uZZ é \"quoted\" \\", first.get("plot"));
    }

    @SuppressWarnings("unchecked")
    public void testCatalogOverTheDiskLimitReportsTooLarge() throws IOException {
        fetcher = new BytesFetcher();
        for (long declared : new long[] {-1, DISK_LIMIT + 1}) {
            fetcher.body = ("[\"" + "x".repeat(DISK_LIMIT) + "\"]").getBytes(StandardCharsets.UTF_8);
            fetcher.declared = declared == -1 ? -1 : fetcher.body.length;
            Map<String, Object> out = (Map<String, Object>) Json.parse(text(catalog("get_vod_streams")));
            assertEquals("code the app falls back on", "ERR_RESPONSE_TOO_LARGE", out.get("code"));
            assertNoFilesLeft();
        }
    }

    @SuppressWarnings("unchecked")
    public void testLargeBodyThatIsNoCatalogIsRefused() throws IOException {
        fetcher = new BytesFetcher();
        for (String body : new String[] {"<html>" + "x".repeat(200) + "</html>", "[{\"name\":\"" + "x".repeat(200)}) {
            fetcher.body = body.getBytes(StandardCharsets.UTF_8);
            Map<String, Object> out = (Map<String, Object>) Json.parse(text(catalog("get_vod_streams")));
            assertEquals("not passed through", "ERR_RESPONSE_TOO_LARGE", out.get("code"));
            assertNoFilesLeft();
        }
    }

    public void testSmallCatalogKeepsTheInMemoryAnswer() throws IOException {
        fetcher = new BytesFetcher();
        fetcher.body = "Not JSON".getBytes(StandardCharsets.UTF_8);
        assertEquals("same as without a spool", "{\"action\":\"get_series\",\"payload\":\"Not JSON\"}", text(catalog("get_series")));
        assertNoFilesLeft();
    }
}
