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
             var extended = new StdioMcpClient("github", "owner/repo", 1, Map.of(), true)) {
            assertEquals(3, legacy.catalog().size());
            assertEquals(4, extended.catalog().size());
            ReviewToolCatalog.validate(legacy.catalog());
            ReviewToolCatalog.validate(extended.catalog(), true);
            assertThrows(SecurityException.class, () -> ReviewToolCatalog.validate(extended.catalog()));
        }
    }

    private static final class Backend implements McpGatewayService.Backend {
        int excerpts;
        boolean corrupt;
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
        public boolean isCurrent(ChangeSnapshot ignored) { return true; }
        public void close() {}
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
            var snapshot = client.snapshot();
            var excerpt = client.excerptAtCommit(snapshot.headSha(), "file.txt", 1, 0);
            assertEquals("b", excerpt.lines().getFirst().text());
            assertThrows(Exception.class, () -> client.excerptAtCommit(snapshot.baseSha(), "file.txt", 1, 0));
            assertEquals(1, backend.excerpts);
        }
    }
}
