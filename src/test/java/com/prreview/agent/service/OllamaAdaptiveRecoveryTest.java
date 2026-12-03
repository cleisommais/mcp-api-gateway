package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.agent.provider.OllamaModelClient;
import com.prreview.common.json.Json;
import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.Coverage;
import com.prreview.domain.model.Finding;
import com.prreview.domain.model.FileChange;
import com.prreview.domain.port.ChangeSource;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OllamaAdaptiveRecoveryTest {
    private static final String OVERFLOW =
            "request (40067 tokens) exceeds the available context size (32768 tokens), try increasing it";
    private static final int FIRST_LINE = 101;
    private static final int LINE_COUNT = 24;
    private static final int FAILED_LINE = FIRST_LINE + 12;

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void actualOllamaOverflowRecoversSegmentsWithoutLosingCoordinatesOrCandidates() throws Exception {
        var calls = startProvider(null);
        ChangeSnapshot snapshot = snapshot();
        var client = model();
        client.metadata();

        var report = new ReviewEngine(32768, 100, "original", 4096, 1)
                .review(source(snapshot), client);

        assertEquals(400, calls.getFirst().status());
        assertTrue(calls.getFirst().providerError().contains(OVERFLOW));
        assertTrue(calls.size() > 2);
        assertTrue(calls.subList(1, calls.size()).stream().allMatch(call -> call.status() == 200));
        assertTrue(calls.subList(1, calls.size()).stream()
                .allMatch(call -> call.userContentBytes() < calls.getFirst().userContentBytes()));

        Set<Integer> expectedLines = expectedLines();
        Set<Integer> requestedLines = unionLines(calls);
        Set<Integer> findingLines = findingLines(report);
        assertEquals(expectedLines, requestedLines, "Every original source coordinate reaches a request");
        assertEquals(expectedLines, findingLines);
        assertEquals(findingLines.size(), Json.list(report.get("findings")).size(),
                "Overlapping segments must not duplicate candidate identities");
        assertEquals("base-snapshot-0123456789abcdef0123456789abcdef", report.get("baseSha"));
        assertEquals("head-snapshot-fedcba9876543210fedcba9876543210", report.get("headSha"));
        assertEquals("complete", report.get("status"));
        Coverage coverage = (Coverage) Json.list(report.get("coverage")).getFirst();
        assertNotNull(coverage);
        assertEquals("analyzed", coverage.status());
        assertEquals(1, Json.list(report.get("coverage")).size());
    }

    @Test
    void anUnrecoverableSegmentLeavesExplicitPartialCoverageAndOnlyPublishesCompletedCandidates()
            throws Exception {
        var calls = startProvider(FAILED_LINE);
        ChangeSnapshot snapshot = snapshot();
        var client = model();
        client.metadata();

        var report = new ReviewEngine(32768, 100, "original", 4096, 1)
                .review(source(snapshot), client);

        assertEquals(400, calls.getFirst().status());
        assertTrue(calls.stream().anyMatch(call -> call.status() == 200));
        assertTrue(calls.stream().anyMatch(call -> call.status() == 400 && call.lines().containsKey(FAILED_LINE)));
        assertEquals("partial", report.get("status"));
        Coverage coverage = (Coverage) Json.list(report.get("coverage")).getFirst();
        assertNotEquals("analyzed", coverage.status());

        Set<Integer> completedLines = new LinkedHashSet<>();
        for (Call call : calls) if (call.status() == 200) completedLines.addAll(call.lines().keySet());
        assertFalse(completedLines.contains(FAILED_LINE));
        Set<Integer> findingLines = findingLines(report);
        assertEquals(completedLines, findingLines,
                "Completed segments retain each candidate once; failed evidence remains uncovered");
        assertEquals(findingLines.size(), Json.list(report.get("findings")).size());
    }

    private List<Call> startProvider(Integer failedLine) throws Exception {
        var calls = new CopyOnWriteArrayList<Call>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (var requestBody = exchange.getRequestBody()) {
                String path = exchange.getRequestURI().getPath();
                if (path.equals("/api/version")) {
                    send(exchange, 200, Map.of("version", "0.40.16"));
                } else if (path.equals("/api/show")) {
                    send(exchange, 200, Map.of(
                            "details", Map.of(),
                            "capabilities", List.of("thinking"),
                            "model_info", Map.of(
                                    "general.architecture", "gpt-oss",
                                    "tokenizer.ggml.pre", "gpt-4o")));
                } else if (path.equals("/api/tags")) {
                    send(exchange, 200, Map.of("models", List.of(Map.of(
                            "name", "gpt-oss:20b",
                            "digest", "a0b38d0b19f7c5dd3589e5e6598edfed41c81969d73f9e4774011c1328e9dad8"))));
                } else if (path.equals("/api/chat")) {
                    Map<String, Object> request = Json.object(
                            new String(requestBody.readAllBytes(), StandardCharsets.UTF_8));
                    Map<String, Object> userMessage = Json.map(Json.list(request.get("messages")).stream()
                            .map(Json::map)
                            .filter(message -> "user".equals(message.get("role")))
                            .findFirst().orElseThrow());
                    String userContent = Json.text(userMessage, "content");
                    Map<String, Object> context = Json.object(userContent);
                    Map<String, Object> file = Json.map(Json.list(context.get("files")).getFirst());
                    Map<String, Object> rawLines = Json.map(file.get("addedLines"));
                    var lines = new LinkedHashMap<Integer, String>();
                    rawLines.forEach((line, text) -> lines.put(Integer.parseInt(line), String.valueOf(text)));
                    int number = calls.size();
                    boolean reject = number == 0 || (failedLine != null && lines.containsKey(failedLine));
                    String providerError = reject ? OVERFLOW : "";
                    calls.add(new Call(
                            reject ? 400 : 200,
                            userContent.getBytes(StandardCharsets.UTF_8).length,
                            lines,
                            providerError));
                    if (reject) {
                        send(exchange, 400, Map.of("error", OVERFLOW));
                    } else {
                        var findings = new ArrayList<Map<String, Object>>();
                        for (var entry : lines.entrySet()) {
                            findings.add(Map.of(
                                    "file", Json.text(file, "path"),
                                    "line", entry.getKey(),
                                    "severity", "LOW",
                                    "claim", "Fixture candidate at " + entry.getKey(),
                                    "explanation", "Integration fixture preserves this source coordinate.",
                                    "evidence", entry.getValue()));
                        }
                        send(exchange, 200, Map.of(
                                "done", true,
                                "done_reason", "stop",
                                "message", Map.of("content", Json.write(Map.of(
                                        "summary", "Recovered",
                                        "findings", findings))),
                                "prompt_eval_count", 100,
                                "eval_count", findings.size()));
                    }
                } else {
                    send(exchange, 404, Map.of("error", "not found"));
                }
            } catch (Exception error) {
                if (exchange.getResponseCode() == -1)
                    send(exchange, 500, Map.of("error", error.getMessage() == null ? "fixture error" : error.getMessage()));
            }
        });
        server.start();
        return calls;
    }

    private OllamaModelClient model() {
        return new OllamaModelClient(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                "gpt-oss:20b",
                32768,
                Duration.ofSeconds(5),
                "low",
                4096);
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, int status, Object body)
            throws java.io.IOException {
        byte[] response = Json.write(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, response.length);
        try (var output = exchange.getResponseBody()) {
            output.write(response);
        }
    }

    private static ChangeSnapshot snapshot() {
        StringBuilder patch = new StringBuilder("@@ -0,0 +")
                .append(FIRST_LINE)
                .append(',')
                .append(LINE_COUNT)
                .append(" @@");
        for (int i = 0; i < LINE_COUNT; i++) {
            patch.append("\n+int value")
                    .append(i)
                    .append(" = ")
                    .append(i)
                    .append("; // ")
                    .append("x".repeat(900));
        }
        return new ChangeSnapshot(
                "github",
                "owner/repo",
                7,
                "Adaptive recovery",
                "",
                "base-snapshot-0123456789abcdef0123456789abcdef",
                "head-snapshot-fedcba9876543210fedcba9876543210",
                "owner/repo",
                "open",
                1,
                true,
                List.of(new FileChange("Added.java", "added", patch.toString(), true, LINE_COUNT, 0, "code")));
    }

    private static ChangeSource source(ChangeSnapshot snapshot) {
        return new ChangeSource() {
            public ChangeSnapshot snapshot() { return snapshot; }
            public String fileAtCommit(String sha, String path) { return ""; }
            public boolean isCurrent(ChangeSnapshot ignored) { return true; }
            public void close() {}
        };
    }

    private static Set<Integer> expectedLines() {
        var lines = new LinkedHashSet<Integer>();
        for (int line = FIRST_LINE; line < FIRST_LINE + LINE_COUNT; line++) lines.add(line);
        return lines;
    }

    private static Set<Integer> unionLines(List<Call> calls) {
        var lines = new LinkedHashSet<Integer>();
        for (Call call : calls) lines.addAll(call.lines().keySet());
        return lines;
    }

    private static Set<Integer> findingLines(Map<String, Object> report) {
        var lines = new LinkedHashSet<Integer>();
        for (Object value : Json.list(report.get("findings"))) {
            Finding finding = (Finding) value;
            assertTrue(lines.add(finding.line()),
                    "Duplicate finding at original source line " + finding.line());
        }
        return lines;
    }

    private record Call(int status, int userContentBytes, Map<Integer, String> lines, String providerError) {}
}
