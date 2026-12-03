package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.FileChange;
import com.prreview.domain.port.ChangeSource;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public class ReviewServiceTest {
    @Test
    void verifiedReviewAccountsForOutstandingFrozenCandidatesThroughServiceWrappers() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Object response = switch (exchange.getRequestURI().getPath()) {
                case "/api/version" -> Map.of("version", "synthetic");
                case "/api/show" -> Map.of("details", Map.of(), "capabilities", List.of("thinking"));
                case "/api/tags" -> Map.of("models", List.of());
                default -> throw new AssertionError("Unexpected verifier call: " + exchange.getRequestURI());
            };
            byte[] bytes = Json.write(response).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
        });
        server.start();
        var model = new com.prreview.domain.port.ReviewModel() {
            public String name() { return "frozen"; }
            public List<Map<String, Object>> outstandingCandidates() {
                return List.of(Map.of("candidateId", "unmatched-1", "file", "missing.java"));
            }
            public com.prreview.domain.model.ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                return new com.prreview.domain.model.ModelGeneration("{\"summary\":\"OK\",\"findings\":[]}", 0, 0, 0);
            }
        };
        try (var session = new ReviewService(Map.of(
                "OLLAMA_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                "REVIEW_MODE", "verified", "REVIEW_INVESTIGATION", "false"),
                "github", "owner/repo", model)) {
            var lifecycle = Json.list(session.review(source()).get("candidateLifecycle"));
            assertEquals(1, lifecycle.size());
            assertEquals("unmatched-1", Json.map(lifecycle.getFirst()).get("candidateId"));
            assertEquals("unmatched-context", Json.map(lifecycle.getFirst()).get("status"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void discoveryUsesTheSharedBudgetAndCannotHideAnUnfinishedSecondPass() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Object response = switch (exchange.getRequestURI().getPath()) {
                case "/api/version" -> Map.of("version", "synthetic");
                case "/api/show" -> Map.of("details", Map.of(), "capabilities", List.of("thinking"));
                case "/api/tags" -> Map.of("models", List.of());
                case "/api/chat" -> {
                    int call = calls.incrementAndGet();
                    yield Map.of("done", true, "done_reason", "stop",
                            "message", Map.of("content", call == 3 ? "{\"requests\":[]}"
                                    : "{\"summary\":\"OK\",\"findings\":[],\"changeDescription\":\"Updates fixture\"}"),
                            "prompt_eval_count", 12, "eval_count", 10);
                }
                default -> throw new AssertionError("Unexpected request");
            };
            byte[] bytes = Json.write(response).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
        });
        server.start();
        try (var session = new ReviewService(Map.of(
                "OLLAMA_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                "REVIEW_DISCOVERY_PASS", "true", "REVIEW_MAX_MODEL_CALLS", "3"),
                "github", "owner/repo")) {
            var report = Json.object(Json.write(session.review(source(1))));
            assertEquals(3, calls.get());
            assertEquals("partial", report.get("status"));
            assertEquals("partial", Json.map(Json.list(report.get("coverage")).getFirst()).get("status"));
            assertEquals("partial", Json.map(Json.list(report.get("segmentCoverage")).getFirst()).get("status"));
            assertTrue(Json.list(report.get("findings")).isEmpty());
            var batch = Json.map(Json.list(Json.map(report.get("discoveryPass")).get("batches")).getFirst());
            assertEquals("failed-initial-findings-preserved", batch.get("status"));
            assertTrue(batch.get("failureDetail").toString().contains("budget exhausted"));
            var attempts = Json.list(Json.map(report.get("inference")).get("attempts"));
            assertEquals(List.of("primary", "clean-audit", "discovery"),
                    attempts.stream().map(Json::map).map(item -> item.get("role")).toList());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reviewUsesOneSnapshotForPreparationAndTheModel() throws Exception {
        var delegate = source();
        var snapshots = new AtomicInteger();
        var source = new ChangeSource() {
            public ChangeSnapshot snapshot() throws Exception {
                if (snapshots.incrementAndGet() != 1) throw new AssertionError("snapshot read twice");
                return delegate.snapshot();
            }
            public String fileAtCommit(String sha, String path) throws Exception {
                assertTrue(List.of("a".repeat(40), "b".repeat(40)).contains(sha));
                return delegate.fileAtCommit(sha, path);
            }
            public boolean isCurrent(ChangeSnapshot snapshot) throws Exception { return delegate.isCurrent(snapshot); }
            public void close() { delegate.close(); }
        };
        var model = new com.prreview.domain.port.ReviewModel() {
            public String name() { return "fixture"; }
            public com.prreview.domain.model.ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                return new com.prreview.domain.model.ModelGeneration("{\"summary\":\"OK\",\"findings\":[]}", 1, 1, 1);
            }
        };
        try (var session = new ReviewService(Map.of(), "github", "owner/repo", model)) {
            assertEquals("complete", session.review(source).get("status"));
            assertEquals(1, snapshots.get());
        }
    }

    @Test
    void truncatedAuditAdaptsLaterFilesWithinSharedCallBudget() throws Exception {
        for (int limit : List.of(2, 6, 7)) {
            var count = new AtomicInteger();
            var thinking = java.util.Collections.synchronizedList(new java.util.ArrayList<Object>());
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                Object response = switch (exchange.getRequestURI().getPath()) {
                    case "/api/version" -> Map.of("version", "synthetic");
                    case "/api/show" -> Map.of("details", Map.of(), "capabilities", List.of("thinking"));
                    case "/api/tags" -> Map.of("models", List.of());
                    case "/api/chat" -> {
                        var request = Json.object(new String(exchange.getRequestBody().readAllBytes(),
                                java.nio.charset.StandardCharsets.UTF_8));
                        assertEquals(32768, Json.map(request.get("options")).get("num_ctx"));
                        thinking.add(request.get("think"));
                        int call = count.incrementAndGet();
                        if (call == 3) assertEquals("low", request.get("think"));
                        String content = call >= 6 ? (call == 6 && limit == 7 ? "{" : "{\"overview\":\"Fixture change\",\"changes\":[\"Updates fixture\"]}")
                                : "{\"summary\":\"OK\",\"findings\":[],\"changeDescription\":\"Updates fixture\"}";
                        yield Map.of("done", true, "done_reason", call == 2 ? "length" : "stop",
                                "message", Map.of("content", content),
                                "load_duration", 12_000_000,
                                "prompt_eval_count", 12, "eval_count", call == 2 ? 8192 : 100);
                    }
                    default -> throw new AssertionError("Unexpected request");
                };
                byte[] bytes = Json.write(response).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
            });
            server.start();
            try (var session = new ReviewService(Map.of(
                    "OLLAMA_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                    "REVIEW_MAX_MODEL_CALLS", Integer.toString(limit)), "github", "owner/repo")) {
                var report = session.review(source(2));
                assertEquals(limit, count.get());
                var attempts = Json.list(Json.map(report.get("inference")).get("attempts"));
                assertEquals(List.of("A.java"), Json.map(attempts.getFirst()).get("files"));
                assertEquals(12L, Json.map(attempts.getFirst()).get("modelLoadMillis"));
                assertEquals(12L, Json.map(attempts.get(1)).get("modelLoadMillis"));
                assertEquals("IncompleteGeneration", Json.map(attempts.get(1)).get("errorType"));
                assertEquals(limit >= 6 ? "complete" : "partial", report.get("status"));
                assertEquals(limit == 7 ? 8792L : limit == 6 ? 8692L : 8292L,
                        Json.map(report.get("usage")).get("outputTokens"));
                assertTrue(report.get("cleanReviewAudit").toString().contains("lower-thinking"));
                if (limit >= 6)
                    assertTrue(report.get("inference").toString().contains("clean-audit-retry"));
                if (limit >= 6) {
                    assertEquals("low", thinking.get(4), "Later clean files must not repeat the exhausted medium audit");
                    assertEquals("Fixture change", Json.map(report.get("changeOverview")).get("overview"));
                    assertFalse(Json.map(report.get("fileSummaries")).isEmpty());
                    assertEquals("review-detailed-v2", report.get("promptVersion"));
                    if (limit == 7) assertEquals(1, report.get("overviewRetries"));
                }
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void defaultsToRetainedOriginalPromptAndAllowsExplicitCalibration() throws Exception {
        for (boolean calibrated : List.of(false, true)) {
            var model =
                    new com.prreview.domain.port.ReviewModel() {
                        public String name() {
                            return "prompt-profile-fixture";
                        }

                        public com.prreview.domain.model.ModelGeneration generate(
                                String system, String context, Map<String, Object> schema)
                                throws Exception {
                            if (calibrated)
                                assertTrue(
                                        system.contains(
                                                "Severity must reflect demonstrated impact"));
                            else assertTrue(system.startsWith(ReviewEngine.SYSTEM));
                            return new com.prreview.domain.model.ModelGeneration(
                                    Json.write(
                                            Map.of(
                                                    "summary",
                                                    "Fixture output",
                                                    "findings",
                                                    List.of())),
                                    1,
                                    1,
                                    1);
                        }
                    };
            Map<String, String> env =
                    calibrated ? Map.of("REVIEW_PROMPT_PROFILE", "calibrated") : Map.of();
            try (var session = new ReviewService(env, "github", "owner/repo", model)) {
                var report = session.review(source());
                assertEquals(
                        calibrated ? "review-calibrated-v2" : "review-original-v4",
                        report.get("promptVersion"));
                assertEquals("complete", report.get("status"));
            }
        }
    }

    private ChangeSource source() {
        return source(1);
    }

    private ChangeSource source(int count) {
        var files = new java.util.ArrayList<FileChange>();
        for (int i = 0; i < count; i++) files.add(new FileChange(
                ((char) ('A' + i)) + ".java", "modified", "@@ -1 +1 @@\n-old();\n+broken();",
                true, 1, 1, "source"));
        var snapshot =
                new ChangeSnapshot(
                        "github",
                        "owner/repo",
                        1,
                        "",
                        "",
                        "a".repeat(40),
                        "b".repeat(40),
                        "owner/repo",
                        "open",
                        count,
                        true,
                        files);
        return new ChangeSource() {
            @Override
            public ChangeSnapshot snapshot() {
                return snapshot;
            }

            @Override
            public String fileAtCommit(String sha, String path) {
                return "broken();";
            }

            @Override
            public boolean isCurrent(ChangeSnapshot ignored) {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    @Test
    void bothRolesShareACallBudgetAndExhaustionIsPartial() throws Exception {
        exercise(false, false);
    }

    @Test
    void reviewDeadlineCancelsAnInFlightCallWithoutFallback() throws Exception {
        exercise(true, false);
    }

    @Test
    void incompleteGenerationsRetainObservedTokensInThePartialReport() throws Exception {
        exercise(false, true);
    }

    @Test
    void reasoningVerifierThatExhaustsOutputGetsOneNonReasoningAttempt() throws Exception {
        var thinking = new java.util.concurrent.CopyOnWriteArrayList<Object>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Object response;
            switch (exchange.getRequestURI().getPath()) {
                case "/api/version" -> response = Map.of("version", "synthetic");
                case "/api/show" -> response = Map.of("details", Map.of(), "capabilities", List.of("thinking"));
                case "/api/tags" -> response = Map.of("models", List.of());
                case "/api/chat" -> {
                    var request = Json.object(new String(exchange.getRequestBody().readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8));
                    boolean verifier = String.valueOf(request.get("model")).equals("verifier-model");
                    if (verifier) thinking.add(request.get("think"));
                    boolean overview = Json.write(request.getOrDefault("format", Map.of())).contains("\"overview\"");
                    String content = verifier
                            ? Json.write(Map.of("decisions", List.of()))
                            : overview ? Json.write(Map.of("overview", "Changed", "changes", List.of()))
                            : Json.write(Map.of("summary", "Clean", "findings", List.of(Map.of(
                                    "file", "A.java", "line", 1, "evidence", "broken();", "severity", "LOW",
                                    "claim", "The call fails.", "explanation", "Concrete failure",
                                    "claimType", "other", "claimNature", "other")), "changeDescription", "Changed"));
                    boolean truncated = verifier && thinking.size() == 1;
                    response = Map.of("done", true, "done_reason", truncated ? "length" : "stop",
                            "message", Map.of("content", content), "prompt_eval_count", 5, "eval_count", 5);
                }
                default -> throw new AssertionError("Unexpected endpoint");
            }
            byte[] bytes = Json.write(response).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        try {
            var env = Map.of("OLLAMA_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                    "REVIEW_MODE", "verified", "VERIFIER_MODEL", "verifier-model", "VERIFIER_THINK", "true",
                    "REVIEW_INVESTIGATION", "false", "REVIEW_TIMEOUT_SECONDS", "5");
            try (var session = new ReviewService(env, "github", "owner/repo")) {
                var report = session.review(source());
                // Output-limit fallback, then one retry for the still-missing decision.
                assertEquals(3, thinking.size());
                assertEquals(true, thinking.get(0));
                assertEquals(false, thinking.get(1));
                var roles = Json.list(Json.map(Json.object(Json.write(report)).get("inference")).get("attempts"))
                        .stream().map(attempt -> Json.map(attempt).get("role")).toList();
                assertTrue(roles.contains("verifier-gpt-oss-low-larger-output-fallback"), roles.toString());
            }
        } finally {
            server.stop(0);
        }
    }

    private void exercise(boolean slow, boolean truncated) throws Exception {
        var count = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    Object response;
                    switch (exchange.getRequestURI().getPath()) {
                        case "/api/version" -> response = Map.of("version", "synthetic");
                        case "/api/show" -> response = Map.of("details", Map.of());
                        case "/api/tags" -> response = Map.of("models", List.of());
                        case "/api/chat" -> {
                            count.incrementAndGet();
                            if (slow)
                                try {
                                    Thread.sleep(2200);
                                } catch (InterruptedException error) {
                                    Thread.currentThread().interrupt();
                                }
                            String result =
                                    Json.write(
                                            Map.of(
                                                    "summary",
                                                    "Bug",
                                                    "findings",
                                                    List.of(
                                                            Map.of(
                                                                    "file",
                                                                    "A.java",
                                                                    "line",
                                                                    1,
                                                                    "evidence",
                                                                    "broken();",
                                                                    "severity",
                                                                    "HIGH",
                                                                    "explanation",
                                                                    "Concrete failure"))));
                            response =
                                    Map.of(
                                            "done",
                                            true,
                                            "done_reason",
                                            truncated ? "length" : "stop",
                                            "message",
                                            Map.of("content", result),
                                            "prompt_eval_count",
                                            12,
                                            "eval_count",
                                            4096);
                        }
                        default -> throw new AssertionError("Unexpected endpoint");
                    }
                    byte[] bytes =
                            Json.write(response).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    try {
                        exchange.sendResponseHeaders(200, bytes.length);
                        try (var output = exchange.getResponseBody()) {
                            output.write(bytes);
                        }
                    } catch (java.io.IOException cancelled) {
                        exchange.close();
                    }
                });
        server.start();
        try {
            var env =
                    Map.of(
                            "OLLAMA_BASE_URL",
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                            "REVIEW_MODE",
                            slow ? "single" : "verified",
                            "REVIEW_MAX_MODEL_CALLS",
                            "1",
                            "REVIEW_TOTAL_SECONDS",
                            slow ? "1" : "30",
                            "REVIEW_TIMEOUT_SECONDS",
                            "5");
            try (var session = new ReviewService(env, "github", "owner/repo")) {
                var report = session.review(source());
                assertEquals("partial", report.get("status"));
                assertEquals(1, count.get());
                if (slow) assertTrue(report.get("errors").toString().contains("TimeoutException"));
                else {
                    assertEquals(
                            "incomplete-or-unresolved",
                            Json.map(report.get("verification")).get("status"));
                    assertEquals("review-detailed-v2+claim-classification-v1", report.get("promptVersion"));
                    assertEquals("candidate-verifier-v1", Json.map(report.get("verification")).get("promptVersion"));
                    assertEquals("candidate-verification-v3", Json.map(report.get("verification")).get("contractVersion"));
                }
                assertEquals(false, Json.map(report.get("inference")).get("automaticFallback"));
                if (truncated) {
                    assertEquals(12L, Json.map(report.get("usage")).get("promptTokens"));
                    assertEquals(4096L, Json.map(report.get("usage")).get("outputTokens"));
                    assertEquals(0L, Json.map(report.get("usage")).get("unknownUsageAttempts"));
                }
            }
        } finally {
            server.stop(0);
        }
    }
}
