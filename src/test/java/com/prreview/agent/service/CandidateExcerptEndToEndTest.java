package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.model.PinnedFileExcerpt;
import com.prreview.domain.port.ReviewModel;
import com.prreview.mcp.client.GatewayMcpClient;
import com.prreview.mcpgateway.McpGatewayApplication;
import com.prreview.mcpgateway.config.McpGatewayConfig;
import com.prreview.mcpgateway.service.McpGatewayService;
import com.prreview.platform.github.client.GitHubChangeSource;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class CandidateExcerptEndToEndTest {
    @Test
    void largeGithubBlobReachesVerifierAndEachDecisionReferenceIsRechecked() throws Exception {
        assertEquals(1, run(false));
        assertEquals(0, run(true));
    }

    private int run(boolean corruptAfterDecision) throws Exception {
        var corrupt = new AtomicBoolean();
        byte[] content = ("broken();\nbroken();\n" + "filler\n".repeat(24_000))
                .getBytes(StandardCharsets.UTF_8);
        var digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + content.length + "\0").getBytes(StandardCharsets.US_ASCII));
        String blob = HexFormat.of().formatHex(digest.digest(content));
        String encoded = Base64.getEncoder().encodeToString(content);
        String head = "b".repeat(40);
        var paths = new ArrayList<String>();
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/", exchange -> {
            String path = exchange.getRequestURI().toString();
            paths.add(path);
            Object value = path.contains("/contents/") ? Map.of("type", "file", "encoding", "base64",
                    "size", content.length, "sha", corrupt.get() ? "0".repeat(40) : blob,
                    "content", encoded)
                    : path.contains("/files?") ? List.of(Map.of("filename", "A.java", "status", "modified",
                            "patch", "@@ -0,0 +1 @@\n+broken();", "additions", 1, "deletions", 0))
                    : Map.of("head", Map.of("sha", head, "repo", Map.of("full_name", "fork/repo")),
                            "base", Map.of("sha", "a".repeat(40)), "changed_files", 1, "title", "test",
                            "body", "", "state", "open");
            byte[] bytes = Json.write(value).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        provider.start();
        String secret = "local-test-" + "x".repeat(32);
        var config = new McpGatewayConfig("poc-worker", 8, List.of(new McpGatewayConfig.Registration(
                "github", "stdio", "com.prreview.mcp.server.github.GitHubMcpServer",
                "0.2.0", "2025-11-25", List.of("owner/repo"))));
        try {
            var github = new GitHubChangeSource(
                    URI.create("http://127.0.0.1:" + provider.getAddress().getPort() + "/"), "owner/repo", 1);
            var backend = new McpGatewayService.Backend() {
                public void verifyCatalog() {}
                public ChangeSnapshot snapshot() throws Exception { return github.snapshot(); }
                public String fileAtCommit(String sha, String path) throws Exception { return github.fileAtCommit(sha, path); }
                public PinnedFileExcerpt excerptAtCommit(String sha, String path, int line, int radius) throws Exception {
                    return github.excerptAtCommit(sha, path, line, radius);
                }
                public boolean isCurrent(ChangeSnapshot ignored) throws Exception { return github.isCurrent(); }
                public void close() {}
            };
            try (var gateway = new McpGatewayApplication(config, secret, 0, (s,r,n) -> backend, e -> {});
                 var client = new GatewayMcpClient(URI.create("http://127.0.0.1:" + gateway.port()),
                         secret, "owner/repo", 1)) {
                var snapshot = client.snapshot();
                var finding = Map.of("file", "A.java", "line", 1, "evidence", "broken();",
                        "claim", "Two declarations cause a defect.", "severity", "HIGH",
                        "explanation", "Duplicate declaration", "claimType", "multiple_occurrences",
                        "claimNature", "other");
                var primary = Map.of("summary", "Review", "findings", List.of(finding));
                var locations = List.of(
                        Map.of("file", "A.java", "line", 1, "column", 1, "text", "broken();"),
                        Map.of("file", "A.java", "line", 2, "column", 1, "text", "broken();"));
                var decision = Map.of("decisions", List.of(Map.of(
                        "index", 0, "verdict", "supported", "reason", "checked",
                        "claimType", "multiple_occurrences", "claimNature", "other",
                        "occurrences", locations, "runtimeEvidence", List.of(),
                        "causalExplanation", Map.of("trigger", "", "executionPath", "", "effect", ""))));
                String primaryJson = Json.write(primary), decisionJson = Json.write(decision);
                var verifier = new CandidateVerifier(model(primaryJson, () -> {}),
                        model(decisionJson, () -> corrupt.set(corruptAfterDecision)), 4000);
                verifier.setSource(path -> client.fileAtCommit(snapshot.headSha(), path),
                        (path, line, radius) -> client.excerptAtCommit(snapshot.headSha(), path, line, radius),
                        List.of(), List.of("A.java"));
                String input = Json.write(Map.of("files", List.of(Map.of(
                        "path", "A.java", "patch", "@@ -0,0 +1 @@\n+broken();"))));
                var generated = verifier.generate("review", input, ReviewEngine.SCHEMA);
                var report = new LinkedHashMap<String, Object>();
                report.put("status", "complete");
                report.put("findings", Json.object(generated.content()).get("findings"));
                report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed")));
                report.put("fileReviews", Map.of());
                report.put("warnings", new ArrayList<String>());
                verifier.annotate(report);
                assertEquals(corruptAfterDecision ? "partial" : "complete", report.get("status"));
                assertTrue(paths.stream().anyMatch(path -> path.contains("/repos/fork/repo/contents/")));
                assertTrue(paths.stream().filter(path -> path.contains("/contents/")).count() >= 3);
                return Json.list(report.get("findings")).size();
            }
        } finally {
            provider.stop(0);
        }
    }

    private ReviewModel model(String output, Runnable callback) {
        return new ReviewModel() {
            public String name() { return "fixture"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                callback.run();
                return new ModelGeneration(output, 1, 1, 1);
            }
        };
    }
}
