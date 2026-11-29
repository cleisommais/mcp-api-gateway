package com.prreview.platform.github.client;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class GitHubExcerptTest {
    private static final String HEAD = "b".repeat(40);

    @Test
    void largeUtf8BlobIsScannedAndBoundedWhileLegacyReadRemainsLimited() throws Exception {
        byte[] content = ("filler\n".repeat(20_000) + "ação 😀\r\nend\n").getBytes(StandardCharsets.UTF_8);
        var response = new AtomicReference<>(blob(content));
        var requests = new ArrayList<String>();
        try (var fixture = new Fixture(response, requests)) {
            var source = fixture.source();
            source.snapshot();
            assertThrows(IOException.class, () -> source.fileAtCommit(HEAD, "file.txt"));
            var result = source.excerptAtCommit(HEAD, "file.txt", 20_001, 1);
            assertEquals(List.of(20_000, 20_001, 20_002),
                    result.lines().stream().map(line -> line.number()).toList());
            assertEquals("ação 😀", result.lines().get(1).text());
            assertEquals(HEAD, result.sha());
            assertTrue(Json.write(result).getBytes(StandardCharsets.UTF_8).length < 128_000);
            assertTrue(requests.stream().anyMatch(path -> path.contains("/repos/fork/repo/contents/")));
            response.set(blob(("x".repeat(8191) + "é😀\n" + "filler\n".repeat(20_000))
                    .getBytes(StandardCharsets.UTF_8)));
            assertTrue(source.excerptAtCommit(HEAD, "file.txt", 1, 0)
                    .lines().getFirst().text().endsWith("é😀"));
            int before = requests.size();
            assertThrows(IllegalArgumentException.class, () -> source.excerptAtCommit("c".repeat(40), "file.txt", 1, 0));
            assertThrows(IllegalArgumentException.class, () -> source.excerptAtCommit(HEAD, "other.txt", 1, 0));
            assertThrows(IllegalArgumentException.class, () -> source.excerptAtCommit(HEAD, "file.txt", 1, 25));
            assertEquals(before, requests.size());
        }
    }

    @Test
    void rejectsCorruptionInvalidUtf8BinaryAndOversizedExcerpt() throws Exception {
        byte[] content = "x\n".repeat(70_000).getBytes(StandardCharsets.UTF_8);
        var response = new AtomicReference<>(blob(content));
        try (var fixture = new Fixture(response, new ArrayList<>())) {
            var source = fixture.source();
            source.snapshot();
            var wrongHash = new java.util.HashMap<>(blob(content));
            wrongHash.put("sha", "0".repeat(40));
            response.set(wrongHash);
            assertThrows(IOException.class, () -> source.excerptAtCommit(HEAD, "file.txt", 1, 0));
            var truncated = new java.util.HashMap<>(blob(content));
            String encoded = (String) truncated.get("content");
            truncated.put("content", encoded.substring(0, encoded.length() - 4));
            response.set(truncated);
            assertThrows(IOException.class, () -> source.excerptAtCommit(HEAD, "file.txt", 1, 0));
            var invalid = new java.util.HashMap<>(blob(content));
            invalid.put("content", encoded + "!!!!");
            response.set(invalid);
            assertThrows(IOException.class, () -> source.excerptAtCommit(HEAD, "file.txt", 1, 0));
            invalid.put("content", encoded + "AAAA");
            response.set(invalid);
            assertThrows(IOException.class, () -> source.excerptAtCommit(HEAD, "file.txt", 1, 0));
            response.set(blob(new byte[]{(byte) 0xc3, 0x28}));
            assertThrows(IOException.class, () -> source.excerptAtCommit(HEAD, "file.txt", 1, 0));
            response.set(blob(new byte[]{'a', 0, 'b'}));
            assertThrows(IOException.class, () -> source.excerptAtCommit(HEAD, "file.txt", 1, 0));
            response.set(blob(("\"\\".repeat(30_000) + "\n").getBytes(StandardCharsets.UTF_8)));
            assertThrows(IOException.class, () -> source.excerptAtCommit(HEAD, "file.txt", 1, 0));
            response.set(blob(("\"".repeat(12_000) + "\n").getBytes(StandardCharsets.UTF_8)));
            var bounded = source.excerptAtCommit(HEAD, "file.txt", 1, 0);
            String text = Json.write(bounded);
            assertTrue(Json.write(Map.of("structuredContent", bounded,
                    "content", List.of(Map.of("type", "text", "text", text))))
                    .getBytes(StandardCharsets.UTF_8).length <= 127_000);
            response.set(blob("x".repeat(1_600_000).getBytes(StandardCharsets.UTF_8)));
            assertTrue(assertThrows(IOException.class,
                    () -> source.excerptAtCommit(HEAD, "file.txt", 1, 0))
                    .getMessage().contains("response exceeded"));
        }
    }

    private static Map<String, Object> blob(byte[] content) throws Exception {
        var digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + content.length + "\0").getBytes(StandardCharsets.US_ASCII));
        return Map.of("type", "file", "encoding", "base64", "size", content.length,
                "sha", HexFormat.of().formatHex(digest.digest(content)),
                "content", Base64.getEncoder().encodeToString(content));
    }

    private static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        Fixture(AtomicReference<Map<String, Object>> blob, List<String> requests) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().toString();
                requests.add(path);
                Object result = path.contains("/contents/") ? blob.get()
                        : path.contains("/files?") ? List.of(Map.of(
                                "filename", "file.txt", "status", "modified", "patch", "@@ -1 +1 @@\n-a\n+b",
                                "additions", 1, "deletions", 1))
                        : Map.of("head", Map.of("sha", HEAD, "repo", Map.of("full_name", "fork/repo")),
                                "base", Map.of("sha", "a".repeat(40)), "changed_files", 1,
                                "title", "test", "body", "", "state", "open");
                byte[] bytes = Json.write(result).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            server.start();
        }
        GitHubChangeSource source() {
            return new GitHubChangeSource(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                    "owner/repo", 1);
        }
        public void close() { server.stop(0); }
    }
}
