package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.model.PinnedFileExcerpt;
import com.prreview.domain.port.ReviewModel;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CandidateExcerptVerifierTest {
    @Test
    void fiveCandidatesAreIndependentWhenExcerptOrDecisionReadFails() throws Exception {
        var all = runFive("none");
        assertEquals("complete", all.get("status"));
        assertEquals(5, Json.list(all.get("findings")).size());

        for (String failure : List.of("initial", "decision")) {
            var report = runFive(failure);
            assertEquals("partial", report.get("status"));
            assertEquals(4, Json.list(report.get("findings")).size());
            var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
            var check = Json.map(Json.list(batch.get("evidenceChecks")).get(1));
            assertEquals("unavailable", check.get("semanticOutcome"));
            assertEquals(failure.equals("initial") ? "candidate-context-unavailable"
                    : "pinned-evidence-unavailable", check.get("evidenceStatus"));
            assertEquals("IOException", check.get("failure"));
            assertEquals(failure.equals("initial") ? List.of(1) : List.of(),
                    batch.get("contextUnavailableCandidates"));
        }
    }

    private Map<String, Object> runFive(String failure) throws Exception {
        var findings = new ArrayList<Object>();
        var decisions = new ArrayList<Object>();
        var lines = new ArrayList<String>();
        var patch = new StringBuilder("@@ -0,0 +1,10 @@\n");
        for (int i = 0; i < 5; i++) {
            String text = "duplicate" + i + "();";
            int line = i * 2 + 1;
            lines.add(text); lines.add(text);
            patch.append('+').append(text).append("\n+").append(text).append('\n');
            findings.add(Map.of("file", "A.java", "line", line, "evidence", text,
                    "claim", "Two declarations cause a defect.", "severity", "HIGH",
                    "explanation", "Duplicate declaration", "claimType", "multiple_occurrences",
                    "claimNature", "other"));
            decisions.add(Map.of("index", i, "verdict", "supported", "reason", "checked",
                    "claimType", "multiple_occurrences", "claimNature", "other",
                    "occurrences", List.of(
                            Map.of("file", "A.java", "line", line, "column", 1, "text", text),
                            Map.of("file", "A.java", "line", line + 1, "column", 1, "text", text)),
                    "runtimeEvidence", List.of(),
                    "causalExplanation", Map.of("trigger", "", "executionPath", "", "effect", "")));
        }
        var decided = new java.util.concurrent.atomic.AtomicBoolean();
        String decisionJson = Json.write(Map.of("decisions", decisions));
        var decisionModel = new ReviewModel() {
            public String name() { return "fixture"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                decided.set(true);
                return new ModelGeneration(decisionJson, 1, 1, 1);
            }
        };
        var verifier = new CandidateVerifier(
                model(Json.write(Map.of("summary", "Review", "findings", findings))), decisionModel, 12000);
        var reads = new AtomicInteger();
        verifier.setSource(path -> { throw new IOException("large"); },
                (path, line, radius) -> {
                    reads.incrementAndGet();
                    if (line == 3 && (failure.equals("initial") && !decided.get()
                            || failure.equals("decision") && decided.get()))
                        throw new IOException("fixture read failure");
                    var entries = new ArrayList<PinnedFileExcerpt.Line>();
                    for (int i = 0; i < lines.size(); i++)
                        if (Math.abs(line - i - 1) <= radius)
                            entries.add(new PinnedFileExcerpt.Line(i + 1, lines.get(i)));
                    return new PinnedFileExcerpt("b".repeat(40), path, "d".repeat(40), entries);
                }, List.of(), List.of("A.java"));
        var generated = verifier.generate("review", Json.write(Map.of("files",
                List.of(Map.of("path", "A.java", "patch", patch.toString())))), ReviewEngine.SCHEMA);
        var report = new LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("findings", Json.object(generated.content()).get("findings"));
        report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed")));
        report.put("fileReviews", Map.of());
        report.put("warnings", new ArrayList<String>());
        verifier.annotate(report);
        assertTrue(reads.get() <= 20);
        return report;
    }

    @Test
    void retainsUnclassifiedAbsenceClaimsButVerifiesPositiveDuplicateLocations() throws Exception {
        var ambiguous = run("other", List.of());
        assertEquals("complete", ambiguous.get("status"));
        assertTrue(Json.list(ambiguous.get("findings")).isEmpty());
        var batch = Json.map(Json.list(Json.map(ambiguous.get("verification")).get("batches")).getFirst());
        var unresolved = Json.map(Json.list(batch.get("evidenceChecks")).getFirst());
        assertEquals("unresolved", unresolved.get("semanticOutcome"));
        assertEquals("partial-excerpt-insufficient", unresolved.get("evidenceStatus"));
        var locations = List.of(
                Map.of("file", "A.java", "line", 1, "column", 1, "text", "broken();"),
                Map.of("file", "A.java", "line", 2, "column", 1, "text", "broken();"));
        var positive = run("multiple_occurrences", locations);
        assertEquals("complete", positive.get("status"));
        assertEquals(1, Json.list(positive.get("findings")).size());
        var invalid = run("multiple_occurrences", List.of(locations.getFirst(),
                Map.of("file", "A.java", "line", 2, "column", 1, "text", "invented")));
        assertEquals("complete", invalid.get("status"));
        assertTrue(Json.list(invalid.get("findings")).isEmpty());
        var changed = run("multiple_occurrences", locations, true);
        assertEquals("complete", changed.get("status"));
        assertTrue(Json.list(changed.get("findings")).isEmpty());
    }

    private Map<String, Object> run(String type, List<?> locations) throws Exception {
        return run(type, locations, false);
    }

    private Map<String, Object> run(String type, List<?> locations, boolean changeAfterDecision) throws Exception {
        var finding = Map.of("file", "A.java", "line", 1, "evidence", "broken();",
                "claim", "The declaration creates a defect.", "severity", "HIGH",
                "explanation", "Duplicate declaration", "claimType", type, "claimNature", "other");
        var primary = Map.of("summary", "Review", "findings", List.of(finding));
        var decision = Map.of("decisions", List.of(Map.of(
                "index", 0, "verdict", "supported", "reason", "checked", "claimType", type,
                "claimNature", "other", "occurrences", locations, "runtimeEvidence", List.of(),
                "causalExplanation", type.equals("other")
                        ? Map.of("trigger", "the changed declaration", "executionPath", "the caller uses it",
                                "effect", "the declared behavior differs")
                        : Map.of("trigger", "", "executionPath", "", "effect", ""))));
        var calls = new AtomicInteger();
        var second = new java.util.concurrent.atomic.AtomicReference<>("broken();");
        String decisionJson = Json.write(decision);
        var decisionModel = new ReviewModel() {
            public String name() { return "fixture"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                if (changeAfterDecision) second.set("changed();");
                return new ModelGeneration(decisionJson, 1, 1, 1);
            }
        };
        var verifier = new CandidateVerifier(model(Json.write(primary)), decisionModel, 4000);
        verifier.setSource(path -> { throw new IOException("large"); },
                (path, line, radius) -> {
                    calls.incrementAndGet();
                    var entries = new ArrayList<PinnedFileExcerpt.Line>();
                    if (Math.abs(line - 1) <= radius) entries.add(new PinnedFileExcerpt.Line(1, "broken();"));
                    if (Math.abs(line - 2) <= radius) entries.add(new PinnedFileExcerpt.Line(2, second.get()));
                    return new PinnedFileExcerpt("b".repeat(40), path, "d".repeat(40), entries);
                }, List.of(), List.of("A.java"));
        String context = Json.write(Map.of("files", List.of(Map.of(
                "path", "A.java", "patch", "@@ -0,0 +1 @@\n+broken();"))));
        var generated = verifier.generate("review", context, ReviewEngine.SCHEMA);
        var report = new LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("findings", Json.object(generated.content()).get("findings"));
        report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed")));
        report.put("fileReviews", Map.of());
        report.put("warnings", new ArrayList<String>());
        verifier.annotate(report);
        assertTrue(calls.get() >= 1);
        return report;
    }

    private ReviewModel model(String output) {
        return new ReviewModel() {
            public String name() { return "fixture"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                return new ModelGeneration(output, 1, 1, 1);
            }
        };
    }
}
