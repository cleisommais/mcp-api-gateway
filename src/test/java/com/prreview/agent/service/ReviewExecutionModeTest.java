package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.FileChange;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.port.ChangeSource;
import com.prreview.domain.port.ReviewModel;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ReviewExecutionModeTest {
    private static final String PATCH = "@@ -1 +1 @@\n-old();\n+broken();";
    private static final String BASE = "a".repeat(40), HEAD = "b".repeat(40);

    @FunctionalInterface
    private interface Generation {
        String generate(String system, String input) throws Exception;
    }

    private static ReviewModel model(Generation generation) {
        return new ReviewModel() {
            public String name() {
                return "synthetic";
            }

            public ModelGeneration generate(String system, String input, Map<String, Object> schema) throws Exception {
                return new ModelGeneration(generation.generate(system, input), 1, 2, 3);
            }
        };
    }

    private static String path(String input) throws java.io.IOException {
        var root = Json.object(input);
        if (root.get("change") instanceof Map<?, ?> change)
            root = Json.map(change);
        assertEquals(HEAD, root.get("headSha"));
        assertEquals(BASE, root.get("baseSha"));
        return Json.text(Json.map(Json.list(root.get("files")).getFirst()), "path");
    }

    private static Map<String, Object> finding(String path) {
        return new LinkedHashMap<>(Map.of("file", path, "line", 1, "evidence", "broken();",
                "claim", "The changed call returns an incorrect result.", "explanation", "Concrete failure.",
                "severity", "MEDIUM", "claimType", "other", "claimNature", "other"));
    }

    private static String primary(Map<String, Object> finding) throws java.io.IOException {
        return Json.write(Map.of("summary", "Review complete.", "findings", List.of(finding),
                "changeDescription", "Changes the call."));
    }

    private static String primary(List<Map<String, Object>> findings) throws java.io.IOException {
        return Json.write(Map.of("summary", "Review complete.", "findings", findings,
                "changeDescription", "Changes the calls."));
    }

    private static String uncertain() throws java.io.IOException {
        return Json.write(Map.of("decisions", List.of(Map.of(
                "index", 0, "verdict", "uncertain", "reason", "Contract unavailable.",
                "claimType", "other", "claimNature", "other", "occurrences", List.of(),
                "runtimeEvidence", List.of(), "counterEvidence", List.of(),
                "causalExplanation", Map.of("trigger", "", "executionPath", "", "effect", "")))));
    }

    private static String outcomeResponse(String input, String verdict) throws java.io.IOException {
        var candidates = Json.list(Json.object(input).get("candidates"));
        var decisions = new ArrayList<Object>();
        for (int index = 0; index < candidates.size(); index++) {
            String path = Json.text(Json.map(candidates.get(index)), "file");
            var decision = new LinkedHashMap<String, Object>();
            decision.put("index", index);
            decision.put("verdict", verdict);
            decision.put("reason", "Checked against pinned context.");
            decision.put("claimType", "other");
            decision.put("claimNature", "other");
            decision.put("occurrences", List.of());
            decision.put("runtimeEvidence", List.of(Map.of(
                    "file", path, "line", 2, "column", 1, "text", "contract();")));
            decision.put("counterEvidence", verdict.equals("disputed")
                    ? List.of(Map.of("file", path, "line", 2, "column", 1, "text", "contract();"))
                    : List.of());
            decision.put("causalExplanation", verdict.equals("uncertain")
                    ? Map.of("trigger", "", "executionPath", "", "effect", "")
                    : Map.of("trigger", "valid input", "executionPath", "caller invokes changed method",
                            "effect", "the result differs from the contract"));
            decisions.add(decision);
        }
        return Json.write(Map.of("decisions", decisions));
    }

    private static ChangeSource source() {
        var snapshot = new ChangeSnapshot("github", "owner/repo", 1, "Change", "", BASE, HEAD,
                "owner/repo", "open", 2, true, List.of(
                        new FileChange("A.java", "modified", PATCH, true, 1, 1, "source"),
                        new FileChange("B.java", "modified", PATCH, true, 1, 1, "source")));
        return new ChangeSource() {
            public ChangeSnapshot snapshot() {
                return snapshot;
            }

            public String fileAtCommit(String sha, String path) {
                assertTrue(List.of(BASE, HEAD).contains(sha));
                return HEAD.equals(sha) ? "broken();\ncontract();" : "old();\ncontract();";
            }

            public boolean isCurrent(ChangeSnapshot actual) {
                assertSame(snapshot, actual);
                return true;
            }

            public void close() {
            }
        };
    }

    private static Map<String, Object> run(CandidateVerifier verifier, boolean separated, String profile, int batches)
            throws Exception {
        return run(verifier, separated, profile, batches, source(), 1);
    }

    private static Map<String, Object> run(CandidateVerifier verifier, boolean separated, String profile, int batches,
            ChangeSource source, int filesPerBatch) throws Exception {
        var report = new ReviewEngine(16384, batches, profile, 1536, filesPerBatch, true)
                .review(source, source.snapshot(), verifier, separated);
        verifier.annotate(report);
        return Json.object(Json.write(report));
    }

    @Test
    void bothProfilesKeepLegacyOrderingAndDeterministicAggregation() throws Exception {
        for (String profile : List.of("original", "calibrated")) {
            Map<String, Object> legacy = null;
            for (boolean separated : List.of(false, true)) {
                var events = new ArrayList<String>();
                var verifier = new CandidateVerifier(
                        model((system, input) -> {
                            events.add("primary:" + path(input));
                            return primary(finding(path(input)));
                        }),
                        model((system, input) -> {
                            events.add("verify:" + path(input));
                            return uncertain();
                        }), 12000);
                verifier.setPublicationGate("recall");
                var report = run(verifier, separated, profile, 10);
                assertEquals(separated
                        ? List.of("primary:A.java", "primary:B.java", "verify:A.java", "verify:B.java")
                        : List.of("primary:A.java", "verify:A.java", "primary:B.java", "verify:B.java"), events);
                assertEquals("complete", report.get("status"));
                assertEquals(true, Json.map(report.get("candidateLifecycleSummary")).get("allAccountedFor"));
                assertEquals(2, Json.list(report.get("findings")).size());
                if (!separated)
                    legacy = report;
                else
                    for (String field : List.of("findings", "summaries", "coverage", "segmentCoverage",
                            "fileReviews", "candidateLifecycle", "candidateOutcomes"))
                        assertEquals(legacy.get(field), report.get(field), field);
            }
        }
    }

    @Test
    void primaryRepairFinishesBeforeAnyVerificationAndKeepsIdentity() throws Exception {
        var events = new ArrayList<String>();
        var verifier = new CandidateVerifier(model((system, input) -> {
            String path = path(input);
            var candidate = finding(path);
            String prefix = "YOUR PREVIOUS RESPONSE FOR THIS SAME INPUT WAS REJECTED FOR THESE FINDINGS: ";
            if (system.contains(prefix)) {
                events.add("repair:" + path);
                String json = system.substring(system.indexOf(prefix) + prefix.length()).split("\n")[0];
                var rejected = Json.<List<Map<String, Object>>>read(json, new io.modelcontextprotocol.json.TypeRef<>() {
                });
                candidate.put("candidateId", rejected.getFirst().get("candidateId"));
            } else {
                events.add("primary:" + path);
                if (path.equals("A.java"))
                    candidate.put("evidence", "not in patch");
            }
            return primary(candidate);
        }), model((system, input) -> {
            events.add("verify:" + path(input));
            return uncertain();
        }), 12000);
        verifier.setPublicationGate("recall");
        var report = run(verifier, true, "original", 10);
        assertEquals(List.of("primary:A.java", "repair:A.java", "primary:B.java", "verify:A.java", "verify:B.java"),
                events);
        assertEquals(2, Json.list(report.get("candidateLifecycle")).size());
        var first = Json.map(Json.list(report.get("candidateLifecycle")).getFirst());
        assertEquals("not in patch", Json.map(first.get("original")).get("evidence"));
        assertEquals("published-unverified", first.get("status"));
        assertEquals(2, Json.list(report.get("findings")).size());
        assertEquals(10, Json.map(report.get("usage")).get("promptTokens"));
    }

    @Test
    void laterVerifierFailurePreservesEveryPrimaryAndExactSegmentCoverage() throws Exception {
        for (boolean separated : List.of(false, true))
            for (String gate : List.of("agreement", "recall")) {
                var verifier = new CandidateVerifier(model((system, input) -> primary(finding(path(input)))),
                        model((system, input) -> {
                            if (path(input).equals("B.java"))
                                throw new java.io.IOException("verifier offline");
                            return uncertain();
                        }), 12000);
                verifier.setPublicationGate(gate);
                var report = run(verifier, separated, "original", 10);
                var lifecycle = Json.list(report.get("candidateLifecycle"));
                assertEquals(2, lifecycle.size());
                assertTrue(lifecycle.stream().map(Json::map).allMatch(item -> item.containsKey("original")
                        && !"unresolved".equals(item.get("status"))));
                var batches = Json.list(Json.map(report.get("verification")).get("batches"));
                assertEquals(2, batches.stream().map(Json::map)
                        .mapToInt(batch -> Json.list(batch.get("primaryFindings")).size()).sum());
                var failure = Json.map(batches.get(1));
                assertEquals("IOException", failure.get("failure"));
                assertTrue(failure.get("failureDetail").toString().toLowerCase(java.util.Locale.ROOT)
                        .contains("verifier"));
                if (gate.equals("agreement")) {
                    assertEquals("partial", report.get("status"));
                    var segments = Json.list(report.get("segmentCoverage"));
                    assertEquals("analyzed", Json.map(segments.getFirst()).get("status"));
                    assertEquals("partial", Json.map(segments.get(1)).get("status"));
                } else
                    assertEquals(2, Json.list(report.get("findings")).size());
            }
    }

    @Test
    void failedPrimaryAndBoundedPlanningStillDrainEarlierCandidates() throws Exception {
        for (boolean failPrimary : List.of(false, true)) {
            var events = new ArrayList<String>();
            var verifier = new CandidateVerifier(model((system, input) -> {
                events.add("primary:" + path(input));
                if (path(input).equals("B.java"))
                    throw new java.io.IOException("primary offline");
                return primary(finding(path(input)));
            }), model((system, input) -> {
                events.add("verify:" + path(input));
                return uncertain();
            }), 12000);
            verifier.setPublicationGate("recall");
            var report = run(verifier, true, "original", failPrimary ? 10 : 1);
            assertEquals(failPrimary
                    ? List.of("primary:A.java", "primary:B.java", "verify:A.java")
                    : List.of("primary:A.java", "verify:A.java"), events);
            assertEquals("partial", report.get("status"));
            assertEquals(1, Json.list(report.get("findings")).size());
            assertEquals("pending", Json.map(Json.list(report.get("segmentCoverage")).get(1)).get("status"));
            assertEquals(failPrimary ? 1 : 0, Json.list(report.get("errors")).size());
        }
    }

    @Test
    void providerResegmentationRemainsInPrimaryPhase() throws Exception {
        var events = new ArrayList<String>();
        var calls = new AtomicInteger();
        var verifier = new CandidateVerifier(model((system, input) -> {
            events.add("primary:" + path(input));
            if (calls.getAndIncrement() == 0)
                throw new ReviewModel.RequestTooLarge();
            return primary(finding(path(input)));
        }), model((system, input) -> {
            events.add("verify:" + path(input));
            return uncertain();
        }), 12000);
        verifier.setPublicationGate("recall");
        var report = run(verifier, true, "calibrated", 3);
        assertEquals(List.of("primary:A.java", "primary:A.java", "primary:B.java", "verify:A.java", "verify:B.java"),
                events);
        assertEquals("complete", report.get("status"));
        assertEquals(3, Json.map(report.get("usage")).get("batches"));
        assertEquals(2, Json.list(report.get("candidateLifecycle")).size());
    }

    @Test
    void verificationFailureDoesNotTaintOtherSegmentsOfTheSameFile() throws Exception {
        String patch = "@@ -0,0 +1,300 @@\n" + java.util.stream.IntStream.rangeClosed(1, 300)
                .mapToObj(line -> "+call" + line + "();").collect(java.util.stream.Collectors.joining("\n"));
        var snapshot = new ChangeSnapshot("github", "owner/repo", 1, "Change", "", BASE, HEAD,
                "owner/repo", "open", 1, true,
                List.of(new FileChange("Large.java", "added", patch, true, 300, 0, "source")));
        var source = new ChangeSource() {
            public ChangeSnapshot snapshot() {
                return snapshot;
            }

            public String fileAtCommit(String sha, String path) {
                return "";
            }

            public boolean isCurrent(ChangeSnapshot actual) {
                return true;
            }

            public void close() {
            }
        };
        var primaryCalls = new AtomicInteger();
        var verificationCalls = new AtomicInteger();
        var verifier = new CandidateVerifier(model((system, input) -> {
            primaryCalls.incrementAndGet();
            var file = Json.map(Json.list(Json.object(input).get("files")).getFirst());
            var added = ReviewEngine.addedLines(Json.text(file, "patch"));
            int line = added.keySet().stream().min(Integer::compareTo).orElseThrow();
            var candidate = finding("Large.java");
            candidate.put("line", line);
            candidate.put("evidence", added.get(line));
            return primary(candidate);
        }), model((system, input) -> {
            assertTrue(primaryCalls.get() > 1);
            if (verificationCalls.getAndIncrement() == 0)
                throw new java.io.IOException("first segment unavailable");
            return uncertain();
        }), 12000);
        var report = new ReviewEngine(16384, 40, "original", 4096, 1)
                .review(source, snapshot, verifier, true);
        verifier.annotate(report);
        report = Json.object(Json.write(report));
        var segments = Json.list(report.get("segmentCoverage"));
        assertTrue(segments.size() > 1);
        assertEquals(1, segments.stream().map(Json::map).filter(item -> "partial".equals(item.get("status"))).count());
        assertEquals(segments.size() - 1, segments.stream().map(Json::map)
                .filter(item -> "analyzed".equals(item.get("status"))).count());
        assertEquals("partial", Json.map(Json.list(report.get("coverage")).getFirst()).get("status"));
        assertEquals(segments.size(), Json.list(report.get("candidateLifecycle")).size());
        assertEquals(segments.size(), verificationCalls.get());
    }

    @Test
    void discoveryAndItsPinnedHandoffsStayWithTheirOriginalBatches() throws Exception {
        var events = new ArrayList<String>();
        var primary = model((system, input) -> {
            events.add("primary:" + path(input));
            return primary(finding(path(input)));
        });
        var discovery = new DiscoveryReviewer(primary, model((system, input) -> {
            events.add("discover:" + path(input));
            return "{\"summary\":\"No additional defects.\",\"findings\":[]}";
        }));
        var plans = new LinkedHashMap<String, List<Object>>();
        for (String name : List.of("A", "B"))
            plans.put(name + ".java", List.of(Map.of(
                    "candidate", 0, "question", "What does this caller require?", "kind", "read",
                    "file", "Helper" + name + ".java", "line", 1, "literal", "")));
        discovery.useRecordedPlans(plans);
        CandidateContext.Reader reader = path -> path.startsWith("Helper")
                ? "contract" + path.charAt(6) + "();"
                : "broken();\ncontract();";
        discovery.setSource(new CandidateContext(reader));
        var verifier = new CandidateVerifier(discovery, model((system, input) -> {
            String path = path(input);
            events.add("verify:" + path);
            assertTrue(input.contains("Helper" + path.charAt(0) + ".java"));
            assertFalse(input.contains("Helper" + (path.startsWith("A") ? "B" : "A") + ".java"));
            return uncertain();
        }), 20000);
        verifier.setSource(reader);
        verifier.setPublicationGate("recall");
        var report = run(verifier, true, "original", 10);
        assertEquals(List.of("primary:A.java", "discover:A.java", "primary:B.java", "discover:B.java",
                "verify:A.java", "verify:B.java"), events);
        assertEquals("complete", report.get("status"));
        for (Object value : Json.list(Json.map(report.get("verification")).get("batches")))
            assertEquals(1, Json.map(value).get("discoveryHandoff"));
    }

    @Test
    void decisionRecoveryCannotReenterThePrimaryPhase() throws Exception {
        var events = new ArrayList<String>();
        var calls = new AtomicInteger();
        var verifier = new CandidateVerifier(model((system, input) -> {
            events.add("primary:" + path(input));
            return primary(finding(path(input)));
        }), model((system, input) -> {
            events.add("verify:" + path(input));
            return calls.getAndIncrement() == 0 ? "{\"decisions\":[]}" : uncertain();
        }), 12000);
        verifier.setPublicationGate("recall");
        var report = run(verifier, true, "original", 10);
        assertEquals(List.of("primary:A.java", "primary:B.java", "verify:A.java", "verify:A.java", "verify:B.java"),
                events);
        assertEquals(2, Json.list(report.get("findings")).size());
        var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
        assertEquals(List.of(0), Json.map(batch.get("decisionRetry")).get("recovered"));
    }

    @Test
    void deferredVerificationPropagatesInterruptionAndFinalizesItsCandidates() throws Exception {
        var primaryCalls = new AtomicInteger();
        var verifier = new CandidateVerifier(model((system, input) -> {
            primaryCalls.incrementAndGet();
            return primary(finding(path(input)));
        }), model((system, input) -> {
            throw new InterruptedException("cancelled");
        }), 12000);
        String context = Json.write(Map.of("baseSha", BASE, "headSha", HEAD, "files", List.of(
                Map.of("path", "A.java", "patch", PATCH, "addedLines", Map.of(1, "broken();"),
                        "removedLines", Map.of(1, "old();")))));
        var prepared = verifier.prepare("review", context, ReviewEngine.SCHEMA);
        assertEquals(1, primaryCalls.get());
        assertThrows(InterruptedException.class, prepared::finish);
        var report = new LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("coverage", List.of());
        report.put("warnings", new ArrayList<>());
        verifier.annotate(report);
        assertEquals("partial", report.get("status"));
        var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
        assertEquals("InterruptedException", batch.get("failure"));
        assertEquals("verification-failed",
                Json.map(Json.list(report.get("candidateLifecycle")).getFirst()).get("status"));
        assertEquals(1, Json.list(batch.get("primaryFindings")).size());
        assertEquals(1, primaryCalls.get());
    }

    @Test
    void serviceUsesOneSharedCallLimitAndExposesBothModes() throws Exception {
        for (String executionMode : List.of("phase-separated", "per-batch")) {
            var calls = new AtomicInteger();
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                Object response = switch (exchange.getRequestURI().getPath()) {
                    case "/api/version" -> Map.of("version", "synthetic");
                    case "/api/show" -> Map.of("details", Map.of(), "capabilities", List.of("thinking"));
                    case "/api/tags" -> Map.of("models", List.of());
                    case "/api/chat" -> {
                        calls.incrementAndGet();
                        var request = Json
                                .object(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                        var messages = Json.list(request.get("messages"));
                        String input = Json.text(Json.map(messages.getLast()), "content");
                        String content = input.contains("\"candidates\"") ? uncertain() : primary(finding(path(input)));
                        yield Map.of("done", true, "done_reason", "stop", "message", Map.of("content", content),
                                "prompt_eval_count", 12, "eval_count", 10);
                    }
                    default -> throw new AssertionError("Unexpected request");
                };
                byte[] bytes = Json.write(response).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (var stream = exchange.getResponseBody()) {
                    stream.write(bytes);
                }
            });
            server.start();
            try (var service = new ReviewService(Map.of(
                    "OLLAMA_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                    "REVIEW_MODE", "verified", "REVIEW_EXECUTION_MODE", executionMode,
                    "REVIEW_INVESTIGATION", "false", "REVIEW_MAX_MODEL_CALLS", "2"),
                    "github", "owner/repo")) {
                var report = service.review(source());
                assertEquals(2, calls.get());
                assertEquals(executionMode, report.get("reviewExecutionMode"));
                assertEquals("partial", report.get("status"));
                assertEquals(executionMode.equals("phase-separated") ? 2 : 1,
                        Json.list(report.get("candidateLifecycle")).size());
                assertEquals(24L, Json.map(report.get("usage")).get("promptTokens"));
                var attempts = Json.list(Json.map(report.get("inference")).get("attempts"));
                assertEquals(
                        executionMode.equals("phase-separated") ? List.of("primary", "primary")
                                : List.of("primary", "verifier"),
                        attempts.stream().map(Json::map).map(item -> item.get("role")).toList());
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void semanticDecisionAndDispositionStayConsistentAcrossExecutionModesAndGates() throws Exception {
        for (boolean separated : List.of(false, true)) {
            for (String gate : List.of("agreement", "evidence", "recall")) {
                for (String semantic : List.of("supported", "refuted", "unresolved")) {
                    String verdict = semantic.equals("supported") ? "supported"
                            : semantic.equals("refuted") ? "disputed" : "uncertain";
                    ReviewModel checker = model((system, input) -> outcomeResponse(input, verdict));
                    var verifier = new CandidateVerifier(
                            model((system, input) -> primary(finding(path(input)))), checker, 12000);
                    verifier.setPublicationGate(gate);
                    verifier.setSource(path -> "broken();\ncontract();\n");
                    if (semantic.equals("refuted"))
                        verifier.setFactualCounterevidenceVerifier((candidate, evidence, payload) -> Json
                                .text(candidate, "claim").equals("The changed call returns an incorrect result."));

                    var report = run(verifier, separated, "calibrated", 10);
                    assertEquals(true, Json.map(report.get("candidateLifecycleSummary")).get("allAccountedFor"),
                            separated + ":" + gate + ":" + semantic);
                    var checks = Json.list(Json.map(report.get("verification")).get("batches")).stream()
                            .map(Json::map)
                            .flatMap(batch -> Json.list(batch.getOrDefault("evidenceChecks", List.of())).stream())
                            .map(Json::map).toList();
                    assertEquals(2, checks.size(), separated + ":" + gate + ":" + semantic);
                    for (var check : checks) {
                        assertEquals("valid", check.get("structuralEvidenceValidity"));
                        assertEquals(semantic, check.get("semanticOutcome"));
                        String expectedDisposition = semantic.equals("refuted") ? "suppress"
                                : semantic.equals("supported") || gate.equals("recall") ? "publish" : "withhold";
                        assertEquals(expectedDisposition, check.get("disposition"));
                        if (semantic.equals("supported"))
                            assertEquals("verified", check.get("status"));
                        else
                            assertNotEquals("verified", check.get("status"));
                    }
                }
            }
        }
    }

    @Test
    void verifierFailureInRecallModePublishesCandidatesAsUnavailableNotVerified() throws Exception {
        for (boolean separated : List.of(false, true)) {
            ReviewModel offline = model((system, input) -> {
                throw new java.io.IOException("verifier offline");
            });
            var verifier = new CandidateVerifier(
                    model((system, input) -> primary(finding(path(input)))), offline, 12000);
            verifier.setPublicationGate("recall");
            verifier.setSource(path -> "broken();\ncontract();\n");

            var report = run(verifier, separated, "calibrated", 10);
            var checks = Json.list(Json.map(report.get("verification")).get("batches")).stream()
                    .map(Json::map)
                    .flatMap(batch -> Json.list(batch.getOrDefault("evidenceChecks", List.of())).stream())
                    .map(Json::map).toList();
            assertEquals(2, checks.size());
            for (var check : checks) {
                assertEquals("unavailable", check.get("semanticOutcome"));
                assertEquals("publish", check.get("disposition"));
                assertNotEquals("verified", check.get("status"));
            }
            assertEquals(2, Json.list(report.get("findings")).size());
        }
    }

    @Test
    void recallRetainsUnavailableCandidateAndMarksMixedBatchCoveragePartialInBothModes() throws Exception {
        String path = "Mixed.java";
        String patch = "@@ -1 +1,2 @@\n-old();\n+broken();\n+brokenAgain();";
        var snapshot = new ChangeSnapshot("github", "owner/repo", 1, "Change", "", BASE, HEAD,
                "owner/repo", "open", 2, true,
                List.of(new FileChange(path, "modified", patch, true, 2, 1, "source")));
        ChangeSource mixedSource = new ChangeSource() {
            public ChangeSnapshot snapshot() { return snapshot; }
            public String fileAtCommit(String sha, String file) {
                assertEquals(path, file);
                assertTrue(List.of(BASE, HEAD).contains(sha));
                return HEAD.equals(sha) ? "broken();\nbrokenAgain();\ncontract();"
                        : "old();\ncontract();";
            }
            public boolean isCurrent(ChangeSnapshot actual) { return actual == snapshot; }
            public void close() {}
        };
        var first = finding(path);
        first.put("claim", "The first changed call is supported.");
        var second = finding(path);
        second.put("line", 2);
        second.put("evidence", "brokenAgain();");
        second.put("claim", "The second changed call is disputed.");

        for (boolean separated : List.of(false, true)) {
            var verifier = new CandidateVerifier(
                    model((system, input) -> primary(List.of(first, second))),
                    model((system, input) -> {
                        var candidates = Json.list(Json.object(input).get("candidates"));
                        String candidatePath = Json.text(Json.map(candidates.getFirst()), "file");
                        var evidence = List.of(Map.of(
                                "file", candidatePath, "line", 3, "column", 1, "text", "contract();"));
                        var supported = Map.of(
                                "index", 0, "verdict", "supported", "reason", "Pinned support is available.",
                                "claimType", "other", "claimNature", "other", "occurrences", List.of(),
                                "runtimeEvidence", evidence, "counterEvidence", List.of(),
                                "causalExplanation", Map.of(
                                        "trigger", "ordinary input", "executionPath", "caller invokes the call",
                                        "effect", "the result follows the pinned contract"));
                        var disputed = Map.of(
                                "index", 1, "verdict", "disputed", "reason", "Counterevidence check is unavailable.",
                                "claimType", "other", "claimNature", "other", "occurrences", List.of(),
                                "runtimeEvidence", List.of(), "counterEvidence", evidence,
                                "causalExplanation", Map.of(
                                        "trigger", "ordinary input", "executionPath", "caller invokes the call",
                                        "effect", "the claim would not occur"));
                        return Json.write(Map.of("decisions", List.of(supported, disputed)));
                    }), 12000);
            verifier.setPublicationGate("recall");
            verifier.setSource(file -> "broken();\nbrokenAgain();\ncontract();");
            verifier.setFactualCounterevidenceVerifier((candidate, evidence, payload) -> {
                if (Json.text(candidate, "claim").equals("The second changed call is disputed."))
                    throw new java.io.IOException("counterevidence context unavailable");
                return false;
            });

            var report = run(verifier, separated, "original", 10, mixedSource, 1);
            assertEquals("partial", report.get("status"), "separated=" + separated);
            assertEquals("partial", Json.map(Json.list(report.get("coverage")).getFirst()).get("status"));
            assertEquals(true, Json.map(report.get("candidateLifecycleSummary")).get("allAccountedFor"));
            assertEquals(2, Json.map(report.get("candidateLifecycleSummary")).get("total"));
            var batches = Json.list(Json.map(report.get("verification")).get("batches"));
            assertEquals(1, batches.size());
            var batch = Json.map(batches.getFirst());
            assertEquals("context-unavailable", batch.get("status"));
            assertEquals(1, batch.get("contextFailures"));
            var incomplete = Json.list(batch.get("incompleteCandidates"));
            assertEquals(1, incomplete.size());
            assertEquals("IOException", Json.map(incomplete.getFirst()).get("detail"));
            assertEquals(Json.list(batch.get("candidateIds")).get(1),
                    Json.map(incomplete.getFirst()).get("candidateId"));

            var checks = Json.list(batch.get("evidenceChecks")).stream().map(Json::map)
                    .collect(java.util.stream.Collectors.toMap(check -> ((Number) check.get("index")).intValue(),
                            check -> check));
            assertEquals("supported", checks.get(0).get("semanticOutcome"));
            assertEquals("published", checks.get(0).get("outcome"));
            assertEquals("unavailable", checks.get(1).get("semanticOutcome"));
            assertEquals("publish", checks.get(1).get("disposition"));
            assertEquals("published-unverified", checks.get(1).get("outcome"));
            assertEquals(List.of("published", "published-unverified"),
                    Json.list(report.get("candidateLifecycle")).stream().map(Json::map)
                            .map(item -> item.get("status")).sorted().toList());
            assertEquals(2, Json.list(report.get("findings")).size());
            assertEquals(1, Json.map(report.get("candidateOutcomes")).get("publishedUnverified"));
            assertEquals("partial", Json.map(Json.list(report.get("segmentCoverage")).getFirst()).get("status"));

            var batchIds = Json.list(batch.get("candidateIds"));
            var lifecycleIds = Json.list(report.get("candidateLifecycle")).stream().map(Json::map)
                    .map(item -> item.get("candidateId")).toList();
            assertEquals(2, new java.util.HashSet<>(batchIds).size());
            assertEquals(new java.util.HashSet<>(batchIds), new java.util.HashSet<>(lifecycleIds),
                    Json.write(report.get("candidateLifecycle")));
            var lifecycleKeys = Json.list(report.get("candidateLifecycle")).stream().map(Json::map)
                    .map(item -> Json.map(item.get("original")))
                    .map(item -> item.get("file") + ":" + item.get("line")).toList();
            var findingKeys = Json.list(report.get("findings")).stream().map(Json::map)
                    .map(item -> item.get("file") + ":" + item.get("line")).toList();
            assertEquals(2, new java.util.HashSet<>(lifecycleKeys).size());
            assertEquals(new java.util.HashSet<>(lifecycleKeys), new java.util.HashSet<>(findingKeys));
        }
    }
}
