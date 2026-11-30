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

    @Test void failedOrOversizedDiscoveryDoesNotReturnACleanPrimaryResult() throws Exception {
        var reviewer = new DiscoveryReviewer(model((system, input) -> output(List.of())),
                model((system, input) -> { throw new java.io.IOException("model timeout"); }));
        reviewer.setSource(context());
        assertThrows(java.io.IOException.class, () -> reviewer.generate("review", INPUT, ReviewEngine.SCHEMA));
        var report = new java.util.LinkedHashMap<String, Object>();
        reviewer.annotate(report);
        assertTrue(report.get("discoveryPass").toString().contains("model timeout"));
        String huge = Json.write(Map.of("files", List.of(Map.of("path", "A.java",
                "patch", "@@ -0,0 +1 @@\n+" + "x".repeat(30_000)))));
        assertThrows(CandidateContext.ContextBudgetExceeded.class,
                () -> reviewer.generate("review", huge, ReviewEngine.SCHEMA));
    }
}
