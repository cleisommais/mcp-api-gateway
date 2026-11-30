package com.prreview.mcpgateway.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.FileChange;
import com.prreview.domain.model.PinnedFileExcerpt;
import com.prreview.mcpgateway.McpGatewayApplication;
import com.prreview.mcp.client.GatewayMcpClient;
import com.prreview.mcp.client.StdioMcpClient;
import com.prreview.mcpgateway.config.ReviewToolCatalog;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class McpGatewayExcerptTest {
    private static final String HEAD = McpGatewayServiceTest.SHA;
    private static final String SECRET = "test-only-" + "x".repeat(32);

    @Test
    void stdioLegacyAndOptInCatalogsAreBothAvailable() {
        try (var legacy = new StdioMcpClient("github", "owner/repo", 1, Map.of());
             var extended = new StdioMcpClient("github", "owner/repo", 1, Map.of(), true);
             var proofs = new StdioMcpClient("github", "owner/repo", 1, Map.of(), true, true)) {
            assertEquals(3, legacy.catalog().size());
            assertEquals(4, extended.catalog().size());
            ReviewToolCatalog.validate(legacy.catalog());
            ReviewToolCatalog.validate(extended.catalog(), true);
            assertEquals(5, proofs.catalog().size());
            ReviewToolCatalog.validate(proofs.catalog(), true, true);
            assertThrows(SecurityException.class, () -> ReviewToolCatalog.validate(extended.catalog()));
            assertThrows(SecurityException.class, () -> ReviewToolCatalog.validate(proofs.catalog(), true));
        }
        try (var search = new StdioMcpClient("github", "owner/repo", 1, Map.of(), true, true, true)) {
            assertEquals(7, search.catalog().size());
            ReviewToolCatalog.validate(search.catalog(), true, true, true);
            assertThrows(SecurityException.class, () -> ReviewToolCatalog.validate(search.catalog(), true, true));
        }
    }

    @Test
    void lineSearchEnforcesPinnedScopeAndLiteralBoundsBeforeBackend() throws Exception {
        var backend = new Backend();
        try (var service = new McpGatewayService(McpGatewayServiceTest.config(8), (s,r,n) -> backend, e -> {})) {
            service.invoke("poc-worker", "github.get_change_snapshot", McpGatewayServiceTest.scope(false));
            var args = McpGatewayServiceTest.scope(true);
            args.put("path", "file.txt"); args.put("literals", List.of("\"operationId\": \""));
            var matches = (com.prreview.domain.model.PinnedLineMatches)
                    service.invoke("poc-worker", "github.find_lines", args);
            assertEquals(List.of(new PinnedFileExcerpt.Line(7, "  \"operationId\": \"x\"")), matches.lines());
            for (var entry : List.of(
                    Map.entry("sha", (Object) "a".repeat(40)), Map.entry("path", "other.txt"),
                    Map.entry("path", "../file.txt"), Map.entry("literals", List.of()),
                    Map.entry("literals", List.of("ab")), Map.entry("literals", List.of("a\nb c")),
                    Map.entry("literals", List.of("abc", "abc")), Map.entry("literals", "abc"),
                    Map.entry("literals", java.util.Collections.nCopies(9, "abc")),
                    Map.entry("repository", "owner/other"))) {
                var invalid = new java.util.HashMap<>(args);
                invalid.put(entry.getKey(), entry.getValue());
                assertThrows(SecurityException.class, () -> service.invoke("poc-worker", "github.find_lines", invalid),
                        entry.toString());
            }
            assertEquals(1, backend.searches);

            var tree = McpGatewayServiceTest.scope(true);
            tree.put("literals", List.of("operationId"));
            var found = (com.prreview.domain.model.PinnedTreeMatches)
                    service.invoke("poc-worker", "github.search_tree", tree);
            assertEquals("unchanged/Caller.java", found.snippets().getFirst().path());
            for (var entry : List.of(
                    Map.entry("sha", (Object) "a".repeat(40)), Map.entry("literals", List.of("ab")),
                    Map.entry("literals", List.of()), Map.entry("repository", "owner/other"),
                    Map.entry("path", "file.txt"))) {
                var invalid = new java.util.HashMap<>(tree);
                invalid.put(entry.getKey(), entry.getValue());
                assertThrows(SecurityException.class, () -> service.invoke("poc-worker", "github.search_tree", invalid),
                        entry.toString());
            }
            assertEquals(1, backend.treeSearches);
            backend.corrupt = true;
            assertThrows(java.io.IOException.class, () -> service.invoke("poc-worker", "github.find_lines", args));
            assertThrows(java.io.IOException.class, () -> service.invoke("poc-worker", "github.search_tree", tree));
        }
    }

    private static final class Backend implements McpGatewayService.Backend {
        int excerpts;
        boolean corrupt;
        int proofs;
        public void verifyCatalog() {}
        public ChangeSnapshot snapshot() {
            return new ChangeSnapshot("github", McpGatewayServiceTest.REPOSITORY, 1, "test", "",
                    "a".repeat(40), HEAD, "fork/repo", "open", 1, true,
                    List.of(new FileChange("file.txt", "modified", "@@ -1 +1 @@\n-a\n+b", true, 1, 1, "source")));
        }
        public String fileAtCommit(String sha, String path) { return "b"; }
        public PinnedFileExcerpt excerptAtCommit(String sha, String path, int line, int radius) {
            excerpts++;
            return new PinnedFileExcerpt(sha, corrupt ? "other.txt" : path, "d".repeat(40),
                    List.of(new PinnedFileExcerpt.Line(line, "b")));
        }
        public com.prreview.domain.model.PinnedLineProof uniqueLineAtCommit(
                String sha, String path, int line, int originalLine, String literal, String evidence) {
            proofs++;
            return new com.prreview.domain.model.PinnedLineProof(sha, corrupt ? "other.txt" : path,
                    "d".repeat(40), line, originalLine, true);
        }
        public boolean isCurrent(ChangeSnapshot ignored) { return true; }
        int searches;
        public com.prreview.domain.model.PinnedLineMatches findLinesAtCommit(String sha, String path, List<String> literals) {
            searches++;
            return new com.prreview.domain.model.PinnedLineMatches(sha, corrupt ? "other.txt" : path, "d".repeat(40),
                    literals, List.of(new PinnedFileExcerpt.Line(7, "  \"operationId\": \"x\"")), false);
        }
        int treeSearches;
        public com.prreview.domain.model.PinnedTreeMatches searchTreeAtCommit(String sha, List<String> literals) {
            treeSearches++;
            return new com.prreview.domain.model.PinnedTreeMatches(corrupt ? "c".repeat(40) : sha, literals,
                    List.of(new com.prreview.domain.model.PinnedTreeMatches.Snippet("unchanged/Caller.java", 7,
                            List.of(new PinnedFileExcerpt.Line(7, "  \"operationId\": \"x\"")))), false, true, 3);
        }
        public void close() {}
    }

    @Test
    void lineProofEnforcesPinnedScopeAndBoundsBeforeBackend() throws Exception {
        var backend = new Backend();
        try (var service = new McpGatewayService(McpGatewayServiceTest.config(8), (s,r,n) -> backend, e -> {})) {
            service.invoke("poc-worker", "github.get_change_snapshot", McpGatewayServiceTest.scope(false));
            var args = McpGatewayServiceTest.scope(true);
            args.put("path", "file.txt"); args.put("line", 1); args.put("originalLine", 2);
            args.put("literal", "  b"); args.put("evidence", "b");
            assertTrue(((com.prreview.domain.model.PinnedLineProof)
                    service.invoke("poc-worker", "github.check_unique_line", args)).unique());
            for (var entry : List.of(
                    Map.entry("sha", (Object) "a".repeat(40)), Map.entry("sha", "c".repeat(40)),
                    Map.entry("path", "../file.txt"), Map.entry("path", "other.txt"),
                    Map.entry("line", 0), Map.entry("originalLine", 0),
                    Map.entry("literal", "b\nother"), Map.entry("evidence", "partial"),
                    Map.entry("literal", "x".repeat(16_001)),
                    Map.entry("jobId", UUID.randomUUID().toString()),
                    Map.entry("repository", "owner/other"), Map.entry("number", 2))) {
                var invalid = new java.util.HashMap<>(args);
                invalid.put(entry.getKey(), entry.getValue());
                assertThrows(SecurityException.class,
                        () -> service.invoke("poc-worker", "github.check_unique_line", invalid));
            }
            assertThrows(SecurityException.class, () -> service.invoke("other-worker", "github.check_unique_line", args));
            var oversized = new java.util.HashMap<>(args);
            oversized.put("literal", "x".repeat(16_001));
            oversized.put("evidence", "x".repeat(16_001));
            assertThrows(SecurityException.class,
                    () -> service.invoke("poc-worker", "github.check_unique_line", oversized));
            oversized.put("literal", "é".repeat(8_001));
            oversized.put("evidence", "é".repeat(8_001));
            assertThrows(SecurityException.class,
                    () -> service.invoke("poc-worker", "github.check_unique_line", oversized));
            var excessiveEscaping = new java.util.HashMap<>(args);
            excessiveEscaping.put("literal", "\u0001".repeat(16_000));
            excessiveEscaping.put("evidence", "\u0001".repeat(16_000));
            assertThrows(SecurityException.class,
                    () -> service.invoke("poc-worker", "github.check_unique_line", excessiveEscaping));
            var extra = new java.util.HashMap<>(args);
            extra.put("extra", "x");
            assertThrows(SecurityException.class,
                    () -> service.invoke("poc-worker", "github.check_unique_line", extra));
            assertEquals(1, backend.proofs);
            backend.corrupt = true;
            assertThrows(java.io.IOException.class,
                    () -> service.invoke("poc-worker", "github.check_unique_line", args));
        }
    }

    @Test
    void lineProofRejectsOversizedResponseEnvelope() {
        String path = "\"".repeat(40_000);
        var proof = new com.prreview.domain.model.PinnedLineProof(HEAD, path, "d".repeat(40), 1, 2, true);
        assertThrows(java.io.IOException.class, () -> proof.checked(HEAD, path, 1, 2));
    }

    @Test
    void enforcesJobResourceShaPathAndRangeBeforeBackend() throws Exception {
        var backend = new Backend();
        try (var service = new McpGatewayService(McpGatewayServiceTest.config(8), (s,r,n) -> backend, e -> {})) {
            service.invoke("poc-worker", "github.get_change_snapshot", McpGatewayServiceTest.scope(false));
            var args = McpGatewayServiceTest.scope(true);
            args.put("path", "file.txt"); args.put("line", 1); args.put("radius", 0);
            assertInstanceOf(PinnedFileExcerpt.class, service.invoke("poc-worker", "github.get_file_excerpt", args));
            for (var entry : List.of(
                    Map.entry("sha", (Object) "a".repeat(40)), Map.entry("sha", "c".repeat(40)),
                    Map.entry("path", "../file.txt"), Map.entry("path", "other.txt"),
                    Map.entry("radius", 25), Map.entry("line", 0),
                    Map.entry("jobId", UUID.randomUUID().toString()),
                    Map.entry("repository", "owner/other"))) {
                var invalid = new java.util.HashMap<>(args);
                invalid.put(entry.getKey(), entry.getValue());
                assertThrows(SecurityException.class,
                        () -> service.invoke("poc-worker", "github.get_file_excerpt", invalid));
            }
            assertThrows(SecurityException.class,
                    () -> service.invoke("other-worker", "github.get_file_excerpt", args));
            assertEquals(1, backend.excerpts);
            backend.corrupt = true;
            assertThrows(java.io.IOException.class,
                    () -> service.invoke("poc-worker", "github.get_file_excerpt", args));
        }
    }

    @Test
    void gatewayClientUsesVersionedProfileWithoutChangingLegacyCatalog() throws Exception {
        var backend = new Backend();
        try (var gateway = new McpGatewayApplication(McpGatewayServiceTest.config(8), SECRET, 0,
                (s,r,n) -> backend, event -> {});
             var client = new GatewayMcpClient(URI.create("http://localhost:" + gateway.port()),
                     SECRET, McpGatewayServiceTest.REPOSITORY, 1)) {
            var uri = URI.create("http://localhost:" + gateway.port() + "/mcp-v2");
            var http = HttpClient.newHttpClient();
            assertEquals(401, http.send(HttpRequest.newBuilder(uri).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(403, http.send(HttpRequest.newBuilder(uri)
                    .header("Authorization", "Bearer " + SECRET)
                    .header("Origin", "https://example.invalid").GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            var proofUri = URI.create("http://localhost:" + gateway.port() + "/mcp-v3");
            assertEquals(401, http.send(HttpRequest.newBuilder(proofUri).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(403, http.send(HttpRequest.newBuilder(proofUri)
                    .header("Authorization", "Bearer " + SECRET)
                    .header("Origin", "https://example.invalid").GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            var snapshot = client.snapshot();
            var excerpt = client.excerptAtCommit(snapshot.headSha(), "file.txt", 1, 0);
            assertEquals("b", excerpt.lines().getFirst().text());
            var proof = client.uniqueLineAtCommit(snapshot.headSha(), "file.txt", 1, 2, "b", "b");
            assertTrue(proof.unique());
            assertThrows(Exception.class, () -> client.excerptAtCommit(snapshot.baseSha(), "file.txt", 1, 0));
            assertThrows(Exception.class,
                    () -> client.uniqueLineAtCommit(snapshot.baseSha(), "file.txt", 1, 2, "b", "b"));
            assertEquals(1, backend.excerpts);
            assertEquals(1, backend.proofs);
        }
    }
}
