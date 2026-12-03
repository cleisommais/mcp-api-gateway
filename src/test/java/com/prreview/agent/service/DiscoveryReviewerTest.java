package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.model.PinnedTreeMatches;
import com.prreview.domain.port.ReviewModel;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DiscoveryReviewerTest {
    private static final String INPUT = """
{"files":[{"path":"A.java","patch":"@@ -0,0 +1,2 @@\\n+broken();\\n+leak();",
"addedLines":{"1":"broken();","2":"leak();"}}]}
""";

    private static Map<String, Object> finding(int line, String evidence) {
        return Map.of("file", "A.java", "line", line, "evidence", evidence, "severity", "HIGH",
                "claim", "The operation fails.", "explanation", "Concrete failure",
                "claimType", "other", "claimNature", "runtime");
    }

    private static ModelGeneration output(List<?> findings) throws Exception {
        return new ModelGeneration(Json.write(Map.of("summary", "Changes", "findings", findings)), 1, 2, 3);
    }

    private static ReviewModel model(Generator generator) {
        return new ReviewModel() {
            public String name() { return "fixture"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) throws Exception {
                return generator.generate(system, input);
            }
        };
    }

    @FunctionalInterface interface Generator {
        ModelGeneration generate(String system, String input) throws Exception;
    }

    private static CandidateContext context() {
        var context = new CandidateContext(path -> "broken();\nleak();");
        context.setTreeSearcher(literals -> PinnedTreeMatches.search("b".repeat(40), literals,
                new TreeMap<>(Map.of("test/contract.java", List.of("caller expects release();"))), true));
        return context;
    }

    @Test
    void discoveryAnchorsDeletedLinesToThePinnedBaseSide() throws Exception {
        String baseSha = "a".repeat(40);
        String change = Json.write(Map.of(
                "baseSha", baseSha, "headSha", "b".repeat(40),
                "files", List.of(Map.of("path", "A.java", "status", "modified",
                        "patch", "@@ -1 +1 @@\n-old();\n+new();",
                        "addedLines", Map.of(1, "new();"), "removedLines", Map.of(1, "old();")))));
        var calls = new AtomicInteger();
        var reviewer = new DiscoveryReviewer(model((system, input) -> output(List.of())),
                model((system, input) -> {
                    if (calls.getAndIncrement() == 0) {
                        assertTrue(input.contains("\"evidenceSide\":\"base\""));
                        assertTrue(input.contains("\"baseSha\":\"" + baseSha + "\""));
                        assertTrue(input.contains("\"evidence\":\"old();\""));
                        return new ModelGeneration(Json.write(Map.of("requests", List.of())), 1, 1, 1);
                    }
                    assertTrue(system.contains("removedLines"));
                    assertTrue(input.contains("\"evidenceSide\":\"base\""));
                    return output(List.of());
                }));
        reviewer.setSource(new CandidateContext(path -> "new();"));
        reviewer.generate("review", change, ReviewEngine.SCHEMA);
        assertEquals(2, calls.get());
    }

    @Test void investigatesAndDiscoversEvenWithAnExistingCandidateWithoutLosingIt() throws Exception {
        var calls = new AtomicInteger();
        var first = finding(1, "broken();");
        var extra = finding(2, "leak();");
        var reviewer = new DiscoveryReviewer(model((system, input) -> output(List.of(first))),
                model((system, input) -> {
                    if (calls.getAndIncrement() == 0) {
                        assertTrue(input.contains("pinnedHeadContext"));
                        assertEquals(List.of(first),
                                Json.list(Json.map(Json.object(input).get("change")).get("existingFindings")));
                        return new ModelGeneration(Json.write(Map.of("requests", List.of(Map.of(
                                "kind", "search", "literal", "release", "question", "What do callers require?")))),
                                1, 2, 3);
                    }
                    assertTrue(input.contains("caller expects release();"));
                    assertTrue(system.contains("not a verification of existing"));
                    assertTrue(system.contains("Do not repeat, reword or merely confirm"));
                    return output(List.of(extra, first));
                }));
        reviewer.setSource(context());
        var generated = reviewer.generate("review", INPUT, ReviewEngine.SCHEMA);
        assertEquals(2, calls.get());
        assertEquals(List.of(first, extra), Json.list(Json.object(generated.content()).get("findings")));
        assertEquals(6, generated.promptTokens());
        var report = new java.util.LinkedHashMap<String, Object>();
        reviewer.annotate(report);
        assertTrue(report.get("discoveryPass").toString().contains("completed"));
        assertTrue(report.get("discoveryPass").toString().contains("included"));
    }

    @Test void contextOnlyModeHandsOffLookupsWithoutNewCandidatesAndRecordedPlansSkipPlanning() throws Exception {
        var first = finding(1, "broken();");
        var calls = new AtomicInteger();
        var live = new DiscoveryReviewer(model((system, input) -> output(List.of(first))),
                model((system, input) -> {
                    calls.incrementAndGet();
                    return new ModelGeneration(Json.write(Map.of("requests", List.of(Map.of(
                            "kind", "search", "literal", "release", "question", "What do callers require?")))),
                            1, 2, 3);
                }), false);
        live.setSource(context());
        var generated = live.generate("review", INPUT, ReviewEngine.SCHEMA);
        assertEquals(1, calls.get());
        assertEquals(List.of(first), Json.list(Json.object(generated.content()).get("findings")));
        var report = new java.util.LinkedHashMap<String, Object>();
        live.annotate(report);
        var batch = Json.map(Json.list(Json.map(report.get("discoveryPass")).get("batches")).getFirst());
        assertEquals("context-only", batch.get("status"));

        var replayed = new DiscoveryReviewer(model((system, input) -> output(List.of(first))),
                model((system, input) -> { throw new AssertionError("A recorded plan must not call the model"); }),
                false);
        replayed.setSource(context());
        replayed.useRecordedPlans(Map.of("A.java", Json.list(batch.get("plannedRequests"))));
        replayed.generate("review", INPUT, ReviewEngine.SCHEMA);
        assertEquals(live.handoff(), replayed.handoff());
        assertTrue(live.handoff().toString().contains("release"));
    }

    @Test void cleanControlsRemainEmptyAndMissingContextCannotSilentlySkipDiscovery() throws Exception {
        var calls = new AtomicInteger();
        var reviewer = new DiscoveryReviewer(model((system, input) -> output(List.of())),
                model((system, input) -> calls.getAndIncrement() == 0
                        ? new ModelGeneration("{\"requests\":[]}", 1, 2, 3) : output(List.of())));
        reviewer.setSource(context());
        assertTrue(Json.list(Json.object(reviewer.generate("review", INPUT, ReviewEngine.SCHEMA)
                .content()).get("findings")).isEmpty());
        var unavailable = new DiscoveryReviewer(model((system, input) -> output(List.of())),
                model((system, input) -> { fail("Missing context cannot reach discovery"); return null; }));
        assertThrows(IllegalStateException.class,
                () -> unavailable.generate("review", INPUT, ReviewEngine.SCHEMA));
    }

    @Test void failedOrOversizedDiscoveryKeepsInitialFindingsAndMakesCoveragePartial() throws Exception {
        var first = finding(1, "broken();");
        var reviewer = new DiscoveryReviewer(model((system, input) -> output(List.of(first))),
                model((system, input) -> { throw new java.io.IOException("model timeout"); }));
        reviewer.setSource(context());
        var generated = reviewer.generate("review", INPUT, ReviewEngine.SCHEMA);
        assertEquals(List.of(first), Json.list(Json.object(generated.content()).get("findings")));
        String huge = Json.write(Map.of("files", List.of(Map.of("path", "B.java",
                "patch", "@@ -0,0 +1 @@\n+" + "x".repeat(30_000)))));
        assertTrue(Json.list(Json.object(reviewer.generate("review", huge, ReviewEngine.SCHEMA).content())
                .get("findings")).contains(first));
        var report = new java.util.LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed"),
                Map.of("file", "B.java", "status", "analyzed"), Map.of("file", "C.java", "status", "analyzed")));
        report.put("warnings", new java.util.ArrayList<String>());
        reviewer.annotate(report);
        assertEquals("partial", report.get("status"));
        var coverage = Json.list(report.get("coverage")).stream().map(Json::map).toList();
        assertTrue(coverage.get(0).get("reason").toString().contains("model timeout"));
        assertTrue(coverage.get(1).get("reason").toString().contains("ContextBudgetExceeded"));
        assertEquals("analyzed", coverage.get(2).get("status"));
        assertTrue(report.get("discoveryPass").toString().contains("failed-initial-findings-preserved"));
    }

    @Test void contextOnlyFailureKeepsStandardVerificationAndCoverageWithAWarning() throws Exception {
        var first = finding(1, "broken();");
        var reviewer = new DiscoveryReviewer(model((system, input) -> output(List.of(first))),
                model((system, input) -> { throw new java.io.IOException("Failed to read value"); }), false);
        reviewer.setSource(context());
        var generated = reviewer.generate("review", INPUT, ReviewEngine.SCHEMA);
        assertEquals(List.of(first), Json.list(Json.object(generated.content()).get("findings")));
        assertTrue(reviewer.handoff().isEmpty());
        var report = new java.util.LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed")));
        report.put("warnings", new java.util.ArrayList<String>());
        reviewer.annotate(report);
        assertEquals("complete", report.get("status"));
        assertEquals("analyzed", Json.map(Json.list(report.get("coverage")).getFirst()).get("status"));
        assertTrue(report.get("warnings").toString().contains("standard context"));
        assertTrue(report.get("discoveryPass").toString().contains("context-unavailable"));
    }
}
