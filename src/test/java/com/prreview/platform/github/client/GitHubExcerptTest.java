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
            assertTrue(source.uniqueLineAtCommit(HEAD, "file.txt", 20_001, 19_999,
                    "ação 😀", "ação 😀").unique());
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
    void lineSearchScansTheVerifiedBlobAndFlagsTruncation() throws Exception {
        String operation = "        \"operationId\": \"confirmBooking\",";
        byte[] content = ("filler\n".repeat(20_000) + operation + "\n" + "    \"operationId\": \"x\",\n".repeat(40))
                .getBytes(StandardCharsets.UTF_8);
        var response = new AtomicReference<>(blob(content));
        try (var fixture = new Fixture(response, new ArrayList<>())) {
            var source = fixture.source();
            source.snapshot();
            var exact = source.findLinesAtCommit(HEAD, "file.txt", List.of("\"operationId\": \"confirmBooking\""));
            assertEquals(List.of(new com.prreview.domain.model.PinnedFileExcerpt.Line(20_001, operation)), exact.lines());
            assertFalse(exact.truncated());
            var broad = source.findLinesAtCommit(HEAD, "file.txt", List.of("\"operationId\": \""));
            assertEquals(32, broad.lines().size());
            assertTrue(broad.truncated());
            assertThrows(IllegalArgumentException.class, () -> source.findLinesAtCommit(HEAD, "file.txt", List.of("ab")));
            assertThrows(IllegalArgumentException.class, () -> source.findLinesAtCommit(HEAD, "other.txt", List.of("abc")));
            var wrongHash = new java.util.HashMap<>(blob(content));
            wrongHash.put("sha", "0".repeat(40));
            response.set(wrongHash);
            assertThrows(IOException.class, () -> source.findLinesAtCommit(HEAD, "file.txt", List.of("abc")));
        }
    }

    @Test
    void treeSearchIndexesVerifiedTextBlobsIncludingUnchangedFiles() throws Exception {
        var blobs = new java.util.LinkedHashMap<String, byte[]>();
        blobs.put("src/caller.ts", "import { target } from './target';\nexport function caller() {\n  return target(1);\n}\n"
                .getBytes(StandardCharsets.UTF_8));
        blobs.put("src/target.ts", "export function target(value: number) {\n  return value;\n}\n"
                .getBytes(StandardCharsets.UTF_8));
        blobs.put("img/logo.png", new byte[] {1, 2, 3});
        blobs.put("src/binary.dat", new byte[] {(byte) 0xff, (byte) 0xfe, 0});
        blobs.put("src/corrupt.ts", "target();\n".getBytes(StandardCharsets.UTF_8));
        var entries = new ArrayList<Object>();
        var bySha = new java.util.HashMap<String, Map<String, Object>>();
        for (var blob : blobs.entrySet()) {
            var data = blob(blob.getValue());
            entries.add(Map.of("path", blob.getKey(), "type", "blob", "sha", data.get("sha"),
                    "size", blob.getValue().length));
            bySha.put(String.valueOf(data.get("sha")), blob.getKey().endsWith("corrupt.ts")
                    ? blob("other();\n".getBytes(StandardCharsets.UTF_8)) : data);
        }
        entries.add(Map.of("path", "src", "type", "tree", "sha", "e".repeat(40)));
        var requests = new ArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().toString();
            requests.add(path);
            Object result = path.contains("/git/trees/") ? Map.of("truncated", false, "tree", entries)
                    : path.contains("/git/blobs/") ? bySha.get(path.substring(path.lastIndexOf('/') + 1))
                    : path.contains("/files?") ? List.of(Map.of("filename", "src/target.ts", "status", "modified",
                            "patch", "@@ -1 +1 @@\n-a\n+b", "additions", 1, "deletions", 1))
                    : Map.of("head", Map.of("sha", HEAD, "repo", Map.of("full_name", "fork/repo")),
                            "base", Map.of("sha", "a".repeat(40)), "changed_files", 1,
                            "title", "test", "body", "", "state", "open");
            byte[] bytes = Json.write(result).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            var source = new GitHubChangeSource(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), "owner/repo", 1);
            source.snapshot();
            var found = source.searchTreeAtCommit(HEAD, List.of("target("));
            // The declaration ranks first; the unchanged caller is found; the corrupt blob is not indexed.
            assertEquals(List.of("src/target.ts", "src/caller.ts"),
                    found.snippets().stream().map(snippet -> snippet.path()).toList());
            assertEquals(3, found.snippets().get(1).line());
            assertEquals(2, found.filesSearched());
            assertFalse(found.complete());
            assertEquals(3, found.scope().excludedFileCount());
            assertTrue(found.scope().excludedFiles().stream().anyMatch(entry -> entry.reason().equals("search-policy")));
            assertTrue(found.scope().excludedFiles().stream().anyMatch(entry -> entry.reason().equals("invalid-utf8")));
            assertTrue(found.scope().excludedFiles().stream().anyMatch(entry -> entry.reason().equals("blob-unavailable-or-invalid")));
            assertTrue(requests.stream().noneMatch(path -> path.contains("/contents/")));
            long blobReads = requests.stream().filter(path -> path.contains("/git/blobs/")).count();
            source.searchTreeAtCommit(HEAD, List.of("caller"));
            assertEquals(blobReads, requests.stream().filter(path -> path.contains("/git/blobs/")).count());
            assertThrows(IllegalArgumentException.class,
                    () -> source.searchTreeAtCommit("a".repeat(40), List.of("target(")));
            assertThrows(IllegalArgumentException.class, () -> source.searchTreeAtCommit(HEAD, List.of("ab")));
        } finally {
            server.stop(0);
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

    @Test
    void uniqueLineProofScansCompleteLargeBlobAndRejectsAmbiguityOrCorruption() throws Exception {
        String prefix = "padding\n".repeat(5110);
        String suffix = "padding\n".repeat(201) + "other\n" + "padding\n".repeat(15_000);
        String literal = "    uniquelyQuoted();";
        String evidence = "uniquelyQuoted();";
        byte[] content = (prefix + literal + "\n" + suffix).getBytes(StandardCharsets.UTF_8);
        assertTrue(content.length > 128_000);
        var response = new AtomicReference<>(blob(content));
        var requests = new ArrayList<String>();
        try (var fixture = new Fixture(response, requests)) {
            var source = fixture.source();
            source.snapshot();
            var proof = source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, literal, evidence);
            assertTrue(proof.unique());
            assertEquals(HEAD, proof.sha());
            assertEquals(blob(content).get("sha"), proof.blobSha());
            assertEquals(5111, proof.line());
            assertEquals(5313, proof.originalLine());
            assertFalse(Json.write(proof).contains(evidence));
            assertTrue(Json.write(proof).getBytes(StandardCharsets.UTF_8).length < 1000);
            assertFalse(source.uniqueLineAtCommit(HEAD, "file.txt", 5112, 5313, literal, evidence).unique());
            assertFalse(source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, "missing", "missing").unique());
            assertFalse(source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, evidence, evidence).unique());

            response.set(blob((prefix + literal + "\n" + suffix + "\t" + evidence + "\n")
                    .getBytes(StandardCharsets.UTF_8)));
            assertFalse(source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, literal, evidence).unique());
            response.set(blob((prefix + literal + "\n" + "padding\n".repeat(201)
                    + "prefix " + evidence + " suffix\n" + "padding\n".repeat(15_000))
                    .getBytes(StandardCharsets.UTF_8)));
            assertFalse(source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, literal, evidence).unique());
            assertFalse(source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313,
                    literal, "  " + evidence + "  ").unique());

            var corrupt = new java.util.HashMap<>(blob(content));
            corrupt.put("sha", "0".repeat(40));
            response.set(corrupt);
            assertThrows(IOException.class,
                    () -> source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, literal, evidence));
            corrupt = new java.util.HashMap<>(blob(content));
            String encoded = (String) corrupt.get("content");
            corrupt.put("content", encoded.substring(0, encoded.length() - 4));
            response.set(corrupt);
            assertThrows(IOException.class,
                    () -> source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, literal, evidence));
            response.set(blob(new byte[]{(byte) 0xc3, 0x28}));
            assertThrows(IOException.class,
                    () -> source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, literal, evidence));
            response.set(blob("x".repeat(1_600_000).getBytes(StandardCharsets.UTF_8)));
            assertThrows(IOException.class,
                    () -> source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, literal, evidence));
            response.set(blob(("x".repeat(128_001) + "\n").getBytes(StandardCharsets.UTF_8)));
            assertThrows(IOException.class,
                    () -> source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, literal, evidence));
            int before = requests.size();
            assertThrows(IllegalArgumentException.class,
                    () -> source.uniqueLineAtCommit("c".repeat(40), "file.txt", 5111, 5313, literal, evidence));
            assertThrows(IllegalArgumentException.class,
                    () -> source.uniqueLineAtCommit(HEAD, "other.txt", 5111, 5313, literal, evidence));
            assertThrows(IllegalArgumentException.class,
                    () -> source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313, "x".repeat(16_001), "x".repeat(16_001)));
            assertThrows(IllegalArgumentException.class,
                    () -> source.uniqueLineAtCommit(HEAD, "file.txt", 5111, 5313,
                            "\u0001".repeat(16_000), "\u0001".repeat(16_000)));
            assertEquals(before, requests.size());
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
