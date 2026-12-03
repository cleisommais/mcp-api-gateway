package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.FileChange;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.port.ChangeSource;
import com.prreview.domain.port.ReviewModel;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public class CandidateVerifierTest {
    @Test
    void verifierReplansOptionalPrimaryContextWithoutLosingCandidate() throws Exception {
        var calls = new AtomicInteger();
        var decider = new ReviewModel() {
            public String name() { return "bounded"; }
            public InputBudget inputBudget(String system, String input, Map<String, Object> schema) {
                return new InputBudget(8192, 0, 0, input.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) throws Exception {
                calls.incrementAndGet();
                var change = Json.map(Json.object(input).get("change"));
                var file = Json.map(Json.list(change.get("files")).getFirst());
                assertEquals(PATCH, file.get("patch"));
                assertFalse(file.containsKey("dependencies"));
                assertEquals("broken();", Json.map(file.get("addedLines")).get("1"));
                return new ModelGeneration(decision("uncertain"), 1, 1, 1);
            }
        };
        var verifier = new CandidateVerifier(model(primary(List.of(finding))), decider, 32768);
        verifier.setSource(path -> "broken();");
        String context = Json.write(Map.of("files", List.of(Map.of("path", "A.java", "status", "modified",
                "patch", PATCH, "addedLines", Map.of(1, "broken();"), "removedLines", Map.of(1, "old();"),
                "dependencies", List.of(Map.of("path", "dep.ts", "content", "x".repeat(9000)))))));
        var result = verifier.generate("review", context, ReviewEngine.SCHEMA);
        var report = new java.util.LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("findings", Json.object(result.content()).get("findings"));
        report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed")));
        report.put("fileReviews", Map.of());
        report.put("warnings", new java.util.ArrayList<String>());
        verifier.annotate(report);
        assertEquals(1, calls.get());
        var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
        assertTrue(Json.list(batch.get("primaryContextOmissions")).stream().map(Json::map)
                .anyMatch(item -> "dependencies".equals(item.get("field")) && "A.java".equals(item.get("file"))));
        assertEquals(1, Json.list(report.get("candidateLifecycle")).size());
    }

    @Test
    void incompleteHistoricalClassificationIsAccountedForWithoutInventingIt() throws Exception {
        var historical = new java.util.LinkedHashMap<>(finding);
        historical.put("candidateId", "historical-1");
        historical.put("originalCandidate", Map.copyOf(historical));
        historical.put("provenance", Map.of("report", "stage-b"));
        var verifier = new CandidateVerifier(trustedReplayModel(Json.write(Map.of("summary", "Review",
                "findings", List.of(historical)))), model(decision("supported")), 8192);
        var report = run(verifier);
        var lifecycle = Json.map(Json.list(report.get("candidateLifecycle")).getFirst());
        assertEquals("historical-1", lifecycle.get("candidateId"));
        assertEquals("incomplete-historical-input", lifecycle.get("status"));
        assertEquals("partial", report.get("status"));
        assertTrue(Json.list(report.get("findings")).isEmpty());
    }

    @Test
    void propagatesNormalizedEvidenceAndPreservesOriginalQuotation() throws Exception {
        var candidate = new java.util.LinkedHashMap<>(finding);
        candidate.put("line", 1);
        candidate.put("evidence", "Line 1: broken();");
        candidate.put("evidenceSide", "head");
        candidate.put("claimType", "other");
        candidate.put("claimNature", "runtime");
        String context = Json.write(Map.of(
                "repository", "owner/repo", "number", 1, "baseSha", "a".repeat(40),
                "headSha", "b".repeat(40),
                "files", List.of(Map.of("path", "A.java", "status", "modified",
                        "patch", "@@ -0,0 +1 @@\n+broken();", "addedLines", Map.of(1, "broken();"),
                        "removedLines", Map.of()))));
        var decider = new ReviewModel() {
            public String name() { return "decider"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) throws Exception {
                var blind = Json.map(Json.list(Json.object(input).get("candidates")).getFirst());
                assertEquals("broken();", blind.get("evidence"));
                assertEquals("Line 1: broken();", blind.get("originalEvidence"));
                String supported = Json.write(Map.of("decisions", List.of(Map.of(
                        "index", 0, "verdict", "supported", "reason", "Established",
                        "claimType", "other", "claimNature", "runtime",
                        "occurrences", List.of(), "counterEvidence", List.of(),
                        "runtimeEvidence", List.of(Map.of("file", "A.java", "line", 2,
                                "column", 1, "text", "caller(broken());")),
                        "causalExplanation", Map.of("trigger", "broken();",
                                "executionPath", "The changed call is reached",
                                "effect", "The operation fails")))));
                return new ModelGeneration(supported, 1, 1, 1);
            }
        };
        var verifier = new CandidateVerifier(model(primary(List.of(candidate))), decider, 8192);
        verifier.setSource(path -> "broken();\ncaller(broken());");
        var report = run(verifier);
        assertEquals("complete", report.get("status"));
        var retained = (com.prreview.domain.model.Finding) Json.list(report.get("findings")).getFirst();
        assertEquals("broken();", retained.evidence());
        assertEquals("head", retained.evidenceSide());
    }

    @Test
    void preservesValidatedBaseEvidenceThroughCandidateLifecycle() throws Exception {
        var deleted = new java.util.LinkedHashMap<>(finding);
        deleted.put("line", 1);
        deleted.put("evidence", "old();");
        deleted.put("evidenceSide", "base");
        deleted.put("claim", "Removing the call leaves the resource open.");
        String baseSha = "a".repeat(40);
        String context = Json.write(Map.of(
                "repository", "owner/repo", "number", 1, "baseSha", baseSha,
                "headSha", "b".repeat(40),
                "files", List.of(Map.of("path", "A.java", "status", "modified",
                        "patch", "@@ -1 +0,0 @@\n-old();", "addedLines", Map.of(), "removedLines", Map.of(1, "old();")))));
        var verifier = new CandidateVerifier(model(primary(List.of(deleted))), model(decision("uncertain")), 8192);
        verifier.setPublicationGate("recall");
        var generated = verifier.generate("review", context, ReviewEngine.SCHEMA);
        var output = Json.object(generated.content());
        var accepted = Json.map(Json.list(output.get("findings")).getFirst());
        assertEquals("base", accepted.get("evidenceSide"));
        assertEquals(baseSha, accepted.get("baseSha"));
        assertEquals(1, accepted.get("line"));

        var report = new java.util.LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("findings", output.get("findings"));
        verifier.annotate(report);
        var lifecycle = Json.map(Json.list(report.get("candidateLifecycle")).getFirst());
        assertEquals("published-unverified", lifecycle.get("status"));
        assertEquals(true, Json.map(report.get("candidateLifecycleSummary")).get("allAccountedFor"));
    }

    @Test void invalidRootAndDuplicateCandidatesStillHaveExplicitLifecycleOutcomes() throws Exception {
        var duplicate=new CandidateVerifier(model(primary(List.of(finding,finding))),model(decision("supported")),3096);
        var report=run(duplicate);
        var lifecycle=Json.list(report.get("candidateLifecycle"));assertEquals(2,lifecycle.size());
        assertEquals(1,lifecycle.stream().map(Json::map).filter(item->"duplicate".equals(item.get("status"))).count());
        assertEquals(true,Json.map(report.get("candidateLifecycleSummary")).get("allAccountedFor"));
        var bad=Json.object(primary(List.of(finding)));bad.put("summary","x".repeat(4001));
        var invalid=run(new CandidateVerifier(model(Json.write(bad)),model(decision("supported")),3096));
        assertEquals("partial",invalid.get("status"));
        assertEquals("invalid-response",Json.map(Json.list(invalid.get("candidateLifecycle")).getFirst()).get("status"));
    }

    @Test
    void duplicateUntrustedCandidateIdsReceiveDistinctLifecycleIdentities() throws Exception {
        var first = new java.util.LinkedHashMap<>(finding);
        first.put("claim", "The first distinct candidate is affected.");
        first.put("candidateId", "model-supplied-duplicate");
        var second = new java.util.LinkedHashMap<>(finding);
        second.put("claim", "The second distinct candidate is affected.");
        second.put("candidateId", "model-supplied-duplicate");
        var firstDecision = Json.map(Json.list(Json.object(decision("uncertain")).get("decisions")).getFirst());
        var secondDecision = new java.util.LinkedHashMap<>(firstDecision);
        secondDecision.put("index", 1);
        String decisions = Json.write(Map.of("decisions", List.of(firstDecision, secondDecision)));
        var verifier = new CandidateVerifier(model(primary(List.of(first, second))), model(decisions), 8192);
        verifier.setPublicationGate("recall");

        var report = run(verifier);
        var lifecycle = Json.list(report.get("candidateLifecycle")).stream().map(Json::map).toList();
        assertEquals(2, lifecycle.size());
        assertNotEquals(lifecycle.get(0).get("candidateId"), lifecycle.get(1).get("candidateId"));
        assertTrue(lifecycle.stream().allMatch(item -> "model-supplied-duplicate".equals(
                item.get("receivedCandidateId"))));
        assertTrue(lifecycle.stream().allMatch(item -> "generated".equals(item.get("identitySource"))));
        assertEquals(true, Json.map(report.get("candidateLifecycleSummary")).get("allAccountedFor"));
    }

    @Test void partialRepairOmissionPreservesEachIdentityAndRejectsUnknownRepairIds() throws Exception {
        for (String gate : List.of("agreement", "recall")) {
            for (boolean unknownId : List.of(false, true)) {
                var first = new java.util.LinkedHashMap<>(finding);
                first.put("evidence", "invalid-one"); first.put("claim", "First objective defect.");
                var second = new java.util.LinkedHashMap<>(finding);
                second.put("evidence", "invalid-two"); second.put("claim", "Second objective defect.");
                var calls = new AtomicInteger();
                ReviewModel proposing = new ReviewModel() {
                    public String name() { return "partial-repair"; }
                    public ModelGeneration generate(String system, String input, Map<String,Object> schema) throws Exception {
                        if (calls.getAndIncrement() == 0) return new ModelGeneration(primary(List.of(first,second)),0,0,0);
                        String prefix = "YOUR PREVIOUS RESPONSE FOR THIS SAME INPUT WAS REJECTED FOR THESE FINDINGS: ";
                        String json = system.substring(system.indexOf(prefix) + prefix.length()).split("\\n")[0];
                        var rejected = Json.<List<Map<String,Object>>>read(json, new io.modelcontextprotocol.json.TypeRef<>(){});
                        var repaired = new java.util.LinkedHashMap<>(finding);
                        repaired.put("claim", first.get("claim"));
                        repaired.put("candidateId", unknownId ? "unknown" : rejected.getFirst().get("candidateId"));
                        return new ModelGeneration(primary(List.of(repaired)),0,0,0);
                    }
                };
                var verifier = new CandidateVerifier(proposing,
                        model(supportedDecision(0, location(2, 1, "caller(broken());"))),3096);
                verifier.setPublicationGate(gate);
                verifier.setSource(path -> "broken();\ncaller(broken());\n");
                var report = run(verifier);
                var lifecycle = Json.list(report.get("candidateLifecycle"));
                assertEquals(2,lifecycle.size());
                assertNotEquals(Json.map(lifecycle.get(0)).get("candidateId"),Json.map(lifecycle.get(1)).get("candidateId"));
                assertTrue(lifecycle.stream().map(Json::map).noneMatch(item -> "unresolved".equals(item.get("status"))));
                int lost = unknownId ? 2 : 1;
                assertEquals(lost,Json.list(report.get(gate.equals("recall") ? "unanchoredCandidates" : "withheldCandidates")).size()
                        + (gate.equals("recall") ? 0 : Json.list(Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst()).getOrDefault("unrecoveredCandidates",List.of())).size()));
                if (gate.equals("agreement")) assertEquals("partial",report.get("status"));
            }
        }
    }
    private static final String PATCH = "@@ -1 +1 @@\n-old();\n+broken();";
    private final Map<String, Object> finding =
            Map.of(
                    "file",
                    "A.java",
                    "line",
                    1,
                    "evidence",
                    "broken();",
                    "claim",
                    "Calling the changed method with a valid input returns the wrong result.",
                    "severity",
                    "HIGH",
                    "explanation",
                    "Concrete failure");

    private ReviewModel model(String output) {
        return new ReviewModel() {
            @Override
            public String name() {
                return "synthetic";
            }

            @Override
            public ModelGeneration generate(
                    String system, String input, Map<String, Object> schema) {
                return new ModelGeneration(output, 1, 10, 5);
            }
        };
    }

    private ReviewModel trustedReplayModel(String output) {
        return new ReviewModel.TrustedCandidateIdentities() {
            @Override
            public String name() {
                return "trusted-replay";
            }

            @Override
            public ModelGeneration generate(
                    String system, String input, Map<String, Object> schema) {
                return new ModelGeneration(output, 1, 10, 5);
            }
        };
    }

    private ChangeSource source() {
        var snapshot =
                new ChangeSnapshot(
                        "github",
                        "owner/repo",
                        1,
                        "title",
                        "description",
                        "a".repeat(40),
                        "b".repeat(40),
                        "owner/repo",
                        "open",
                        1,
                        true,
                        List.of(new FileChange("A.java", "modified", PATCH, true, 1, 1, "source")));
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

    private String primary(List<?> findings) throws Exception {
        var classified = new java.util.ArrayList<Object>();
        for (Object value : findings) {
            var candidate = new java.util.LinkedHashMap<>(Json.map(value));
            candidate.putIfAbsent("claimType", "other");
            candidate.putIfAbsent("claimNature", "other");
            classified.add(candidate);
        }
        return Json.write(Map.of("summary", "Review", "findings", classified));
    }

    private String decision(String verdict) throws Exception {
        return Json.write(
                Map.of(
                        "decisions",
                        List.of(
                                Map.of(
                                        "index",
                                        0,
                                        "verdict",
                                        verdict,
                                        "reason",
                                        "Checked against pinned code",
                                        "claimType", "other",
                                        "claimNature", "other",
                                        "occurrences", List.of(),
                                        "runtimeEvidence", List.of(),
                                        "causalExplanation", Map.of(
                                                "trigger", "", "executionPath", "", "effect", "")))));
    }

    private String supportedDecision(int index, Map<String, Object> evidence) throws Exception {
        return Json.write(Map.of("decisions", List.of(Map.of(
                "index", index, "verdict", "supported", "reason", "Checked against pinned code",
                "claimType", "other", "claimNature", "other", "occurrences", List.of(),
                "runtimeEvidence", List.of(evidence), "counterEvidence", List.of(),
                "causalExplanation", Map.of(
                        "trigger", "valid input", "executionPath", "caller invokes changed method",
                        "effect", "wrong result is returned")))));
    }

    private Map<String, Object> run(CandidateVerifier model) throws Exception {
        var report = new ReviewEngine(16384, 4, "calibrated", 4096).review(source(), model);
        model.annotate(report);
        return report;
    }

    @Test
    void lateIncompleteFlagKeepsVerifierWithinBudgetWithoutDroppingEvidence() throws Exception {
        String evidence = "const value = FooSymbol();";
        String source = "import { FooSymbol } from 'external-package';\n" + evidence + "\n"
                + "// filler\n".repeat(2200);
        String context = Json.write(Map.of("files", List.of(Map.of("path", "A.java",
                "patch", "@@ -0,0 +1,2 @@\n+import { FooSymbol } from 'external-package';\n+" + evidence))));
        var candidate = new java.util.LinkedHashMap<>(finding);
        candidate.put("line", 2);
        candidate.put("evidence", evidence);
        candidate.put("claim", "FooSymbol fails when invoked.");
        candidate.put("explanation", "FooSymbol causes a failure.");
        var blind = Map.of("file", "A.java", "line", 2, "evidence", evidence,
                "claim", "FooSymbol fails when invoked.", "evidenceSide", "head");
        var legacyPayload = Map.of("change", Json.object(context), "candidates", List.of(blind),
                "pinnedHeadContext", Map.of("A.java", Map.of("complete", true, "content", source)),
                "pinnedRelatedContext", Map.of(), "pinnedContractOperations", List.of());
        int budget = Json.write(legacyPayload).getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 5;

        for (boolean tooSmall : List.of(false, true)) {
            int limit = tooSmall ? 200 : budget;
            var calls = new AtomicInteger();
            String decisionJson = decision("uncertain");
            var checker = new ReviewModel() {
                public String name() { return "fixture"; }
                public ModelGeneration generate(String system, String input, Map<String, Object> schema)
                        throws Exception {
                    calls.incrementAndGet();
                    var payload = Json.object(input);
                    assertTrue(input.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= limit);
                    assertEquals(Json.object(context), payload.get("change"));
                    assertEquals(List.of(blind), payload.get("candidates"));
                    assertEquals(true, payload.get("relatedContextIncomplete"));
                    var head = Json.map(Json.map(payload.get("pinnedHeadContext")).get("A.java"));
                    assertEquals(false, head.get("complete"));
                    assertTrue(head.get("locations").toString().contains("2: " + evidence));
                    return new ModelGeneration(decisionJson, 1, 1, 1);
                }
            };
            var verifier = new CandidateVerifier(model(primary(List.of(candidate))), checker, limit);
            verifier.setSource(path -> source);
            var generated = verifier.generate("review", context, ReviewEngine.SCHEMA);
            var report = new java.util.LinkedHashMap<String, Object>();
            report.put("status", "complete");
            report.put("findings", Json.object(generated.content()).get("findings"));
            report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed")));
            report.put("fileReviews", Map.of());
            report.put("warnings", new java.util.ArrayList<String>());
            verifier.annotate(report);
            assertEquals(tooSmall ? 0 : 1, calls.get());
            assertTrue(Json.list(report.get("findings")).isEmpty());
        }
    }

    @Test
    void verifierBudgetDropsOptionalHeadContextButPreservesPatchAndCandidate() throws Exception {
        String head = "broken();\n" + "padding\n".repeat(9_000);
        String context = Json.write(Map.of("files", List.of(Map.of(
                "path", "A.java", "patch", PATCH))));
        var blind = Map.of("file", "A.java", "line", 1, "evidence", "broken();",
                "claim", finding.get("claim"), "evidenceSide", "head");
        var formerlyAllowed = Map.of("change", Json.object(context), "candidates", List.of(blind),
                "pinnedHeadContext", Map.of("A.java", Map.of("complete", true, "content", head)),
                "pinnedRelatedContext", Map.of(), "pinnedContractOperations", List.of(),
                "contractContextIncomplete", false, "relatedContextIncomplete", false);
        assertTrue(Json.write(formerlyAllowed).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 26_172);
        var estimator = new com.prreview.agent.provider.OllamaModelClient(
                java.net.URI.create("http://127.0.0.1:1/"), "fixture", 32768,
                java.time.Duration.ofSeconds(1), false, 4096);
        var calls = new AtomicInteger();
        var backend = new ReviewModel() {
            public String name() { return "budgeted-fixture"; }
            public InputBudget inputBudget(String system, String input, Map<String, Object> schema) throws Exception {
                return estimator.inputBudget(system, input, schema);
            }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) throws Exception {
                calls.incrementAndGet();
                assertTrue(inputBudget(system, input, schema).fits());
                var payload = Json.object(input);
                assertEquals(Json.object(context), payload.get("change"));
                assertEquals(List.of(blind), payload.get("candidates"));
                var headContext = Json.map(Json.map(payload.get("pinnedHeadContext")).get("A.java"));
                assertEquals(false, headContext.get("complete"));
                assertTrue(headContext.get("locations").toString().contains("1: broken();"));
                return new ModelGeneration(decision("uncertain"), 1, 1, 1);
            }
        };
        var checker = new JsonRetryModel(backend, "verifier", new java.util.ArrayList<>());
        var model = new CandidateVerifier(model(primary(List.of(finding))), checker, 32768 - 4096);
        model.setSource(path -> head);
        var output = model.generate("review", context, ReviewEngine.SCHEMA);
        assertEquals(1, calls.get());
        assertTrue(Json.list(Json.object(output.content()).get("findings")).isEmpty());
        var report = reportFor(model, output);
        assertEquals("complete", report.get("status"));
        assertTrue(Json.list(report.get("findings")).isEmpty());
        var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
        var budget = Json.map(batch.get("requestBudget"));
        assertEquals(true, budget.get("includesRetry"));
        assertTrue(((Number) budget.get("requestBytes")).longValue() + 4096 + 1024 <= 32768);
    }

    @Test
    void verifierBudgetRetainsMandatoryOversizeWithoutCallingVerifier() throws Exception {
        String context = Json.write(Map.of("files", List.of(Map.of(
                "path", "A.java", "patch", PATCH + "\n " + "x".repeat(80_000)))));
        var blind = Map.of("file", "A.java", "line", 1, "evidence", "broken();",
                "claim", finding.get("claim"));
        var formerlyAllowed = Map.of("change", Json.object(context), "candidates", List.of(blind),
                "pinnedHeadContext", Map.of(), "pinnedRelatedContext", Map.of(),
                "pinnedContractOperations", List.of(), "contractContextIncomplete", false,
                "relatedContextIncomplete", false);
        assertTrue(Json.write(formerlyAllowed).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 26_172);
        var estimator = new com.prreview.agent.provider.OllamaModelClient(
                java.net.URI.create("http://127.0.0.1:1/"), "fixture", 32768,
                java.time.Duration.ofSeconds(1), false, 4096);
        var checker = new ReviewModel() {
            public String name() { return "must-not-run"; }
            public InputBudget inputBudget(String system, String input, Map<String, Object> schema) throws Exception {
                return estimator.inputBudget(system, input, schema);
            }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                fail("Oversized mandatory change must not reach the verifier"); return null;
            }
        };
        var model = new CandidateVerifier(model(primary(List.of(finding))), checker, 32768 - 4096);
        model.setSource(path -> "broken();");
        var output = model.generate("review", context, ReviewEngine.SCHEMA);
        var report = reportFor(model, output);
        assertEquals("partial", report.get("status"));
        assertTrue(Json.list(report.get("findings")).isEmpty());
        var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
        assertEquals("context-budget-exceeded; original context preserved", batch.get("failureDetail"));
        assertEquals(finding.get("evidence"),
                Json.map(Json.list(batch.get("primaryFindings")).getFirst()).get("evidence"));
    }

    private Map<String, Object> reportFor(CandidateVerifier model, ModelGeneration generated) throws Exception {
        var report = new java.util.LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("findings", Json.object(generated.content()).get("findings"));
        report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed")));
        report.put("fileReviews", Map.of());
        report.put("warnings", new java.util.ArrayList<String>());
        model.annotate(report);
        return report;
    }

    @Test
    void mixedBatchVerifiesTheValidCandidateAndRetriesOnlyTheInvalidOne() throws Exception {
        var invalid = new java.util.LinkedHashMap<>(finding);
        invalid.put("line", 99);
        invalid.put("evidence", "not in the patch();");
        var systems = new java.util.ArrayList<String>();
        var primaryModel = new ReviewModel() {
            public String name() { return "mixed"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) throws Exception {
                systems.add(system);
                return new ModelGeneration(primary(List.of(finding, invalid)), 1, 10, 5);
            }
        };
        var verifier = new ReviewModel() {
            public String name() { return "checker"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) throws Exception {
                assertEquals(1, Json.list(Json.object(input).get("candidates")).size());
                return new ModelGeneration(supportedDecision(0, location(2, 1, "caller(broken());")), 1, 10, 5);
            }
        };
        var checked = new CandidateVerifier(primaryModel, verifier, 3096);
        checked.setSource(path -> "broken();\ncaller(broken());\n");
        var report = run(checked);
        assertEquals(2, systems.size());
        assertTrue(systems.get(1).contains("not in the patch();"));
        assertFalse(systems.get(1).contains("\"evidence\":\"broken();\""));
        assertEquals(1, Json.list(report.get("findings")).size());
        assertEquals("partial", report.get("status"));
        var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
        assertEquals("supported", batch.get("status"));
        assertEquals(1, Json.list(batch.get("unrecoveredCandidates")).size());
        var coverage = Json.map(Json.list(Json.object(Json.write(report)).get("coverage")).getFirst());
        assertEquals("partial", coverage.get("status"));
        assertTrue(coverage.get("reason").toString().contains("remained invalid after one structured retry"));
        var checkReport = new java.util.LinkedHashMap<>(report);
        checkReport.put("current", true);
        checkReport.put("enumerationComplete", true);
        assertEquals("failure",
                com.prreview.platform.github.service.GitHubCheckPublisher.conclusion(checkReport));
    }

    private Map<String, Object> decisionAt(int index, String verdict) {
        return Map.of("index", index, "verdict", verdict, "reason", "Checked against pinned code",
                "claimType", "other", "claimNature", "other", "occurrences", List.of(),
                "runtimeEvidence", List.of(location(2, 1, "caller(broken());")), "counterEvidence", List.of(),
                "causalExplanation", Map.of("trigger", "valid input",
                        "executionPath", "caller invokes changed method", "effect", "wrong result is returned"));
    }

    @Test
    void omittedVerifierDecisionIsRetriedForThatIndexOnlyAndNeverErasesValidOnes() throws Exception {
        var second = new java.util.LinkedHashMap<>(finding);
        second.put("claim", "Calling the changed method twice leaks the connection.");
        for (boolean recovers : List.of(true, false)) {
            var systems = new java.util.ArrayList<String>();
            var verifier = new ReviewModel() {
                public String name() { return "partial-checker"; }
                public ModelGeneration generate(String system, String input, Map<String, Object> schema) throws Exception {
                    systems.add(system);
                    var decisions = systems.size() == 1 ? List.of(decisionAt(0, "supported"))
                            : recovers ? List.of(decisionAt(1, "supported"), decisionAt(0, "disputed"))
                            : List.<Object>of();
                    return new ModelGeneration(Json.write(Map.of("decisions", decisions)), 1, 10, 5);
                }
            };
            var checked = new CandidateVerifier(model(primary(List.of(finding, second))), verifier, 3096);
            checked.setSource(path -> "broken();\ncaller(broken());\n");
            var report = run(checked);
            assertEquals(2, systems.size());
            assertTrue(systems.get(1).contains("MISSING OR INVALID FOR THESE CANDIDATE INDEXES: {\"1\""));
            var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
            // The retry may not overturn index 0, which already had a valid decision.
            assertEquals(recovers ? 2 : 1, Json.map(report.get("candidateOutcomes")).get("published"));
            assertEquals(recovers ? "complete" : "partial", report.get("status"));
            assertEquals(recovers ? "supported" : "partially-verified", batch.get("status"));
            if (!recovers) {
                assertEquals(1, Json.list(batch.get("incompleteCandidates")).size());
                var coverage = Json.map(Json.list(Json.object(Json.write(report)).get("coverage")).getFirst());
                assertTrue(coverage.get("reason").toString().contains("Verifier decisions missing or invalid"));
                assertEquals(1, Json.map(report.get("candidateOutcomes")).get("notVerified"));
            }
        }
    }

    @Test
    void discoveryLookupsAreReexecutedForTheVerifierWithoutAnInvestigator() throws Exception {
        String input = Json.write(Map.of("files", List.of(Map.of("path", "A.java", "patch", PATCH))));
        var discovery = new DiscoveryReviewer(model(primary(List.of(finding))), new ReviewModel() {
            int calls;
            public String name() { return "discovery"; }
            public ModelGeneration generate(String system, String text, Map<String, Object> schema) throws Exception {
                return calls++ == 0
                        ? new ModelGeneration(Json.write(Map.of("requests", List.of(Map.of("kind", "search",
                                "literal", "release", "question", "What do callers require?")))), 1, 2, 3)
                        : new ModelGeneration(primary(List.of()), 1, 2, 3);
            }
        });
        CandidateContext.TreeSearcher searcher = literals -> com.prreview.domain.model.PinnedTreeMatches.search(
                "b".repeat(40), literals,
                new java.util.TreeMap<>(Map.of("test/Caller.java", List.of("caller expects release();"))), true);
        var discoveryContext = new CandidateContext(path -> "broken();");
        discoveryContext.setTreeSearcher(searcher);
        discovery.setSource(discoveryContext);
        var seen = new java.util.ArrayList<String>();
        var verifier = new ReviewModel() {
            public String name() { return "checker"; }
            public ModelGeneration generate(String system, String text, Map<String, Object> schema) throws Exception {
                seen.add(text);
                return new ModelGeneration(decision("uncertain"), 1, 10, 5);
            }
        };
        var model = new CandidateVerifier(discovery, verifier, 3096);
        model.setSource(path -> "broken();");
        model.setHandoffSearcher(searcher);
        model.generate("review", input, ReviewEngine.SCHEMA);
        assertEquals(1, seen.size());
        assertTrue(seen.getFirst().contains("caller expects release();"));
        var batch = Json.map(Json.list(Json.map(reportFor(model, new ModelGeneration(primary(List.of()), 1, 1, 1))
                .get("verification")).get("batches")).getFirst());
        // The explicit request plus the candidate seed included by discovery.
        assertEquals(2, batch.get("discoveryHandoff"));
        assertTrue(batch.get("investigation").toString().contains("origin=discovery"));
    }

    private String dispute(List<?> counterEvidence) throws Exception {
        return Json.write(Map.of("decisions", List.of(Map.of(
                "index", 0, "verdict", "disputed", "reason", "The guard on line 2 prevents the failure",
                "claimType", "other", "claimNature", "other", "occurrences", List.of(),
                "runtimeEvidence", List.of(), "counterEvidence", counterEvidence,
                "causalExplanation", Map.of(
                        "trigger", "Calling the changed method with valid input",
                        "executionPath", "The guard prevents the changed method from returning an invalid result",
                        "effect", "The wrong result is prevented")))));
    }

    private Map<String, Object> runDisputed(List<?> counterEvidence) throws Exception {
        var verifier = new CandidateVerifier(model(primary(List.of(finding))), model(dispute(counterEvidence)), 3096);
        verifier.setSource(path -> "broken();\nguardAgainstFailure();\n");
        return run(verifier);
    }

    @Test
    void refutationWithVerifiedCounterEvidenceIsTerminalAndRetained() throws Exception {
        for (String gate : List.of("agreement", "evidence", "recall")) {
            var verifier = new CandidateVerifier(model(primary(List.of(finding))),
                    model(dispute(List.of(Map.of("file", "A.java", "line", 2, "column", 1,
                            "text", "guardAgainstFailure();")))), 3096);
            verifier.setSource(path -> "broken();\nguardAgainstFailure();\n");
            verifier.setPublicationGate(gate);
            verifier.setFactualCounterevidenceVerifier((candidate, evidence, payload) -> true);
            var report = Json.object(Json.write(run(verifier)));
            assertEquals("complete", report.get("status"), gate);
            assertEquals("analyzed", Json.map(Json.list(report.get("coverage")).getFirst()).get("status"));
            assertTrue(Json.list(report.get("findings")).isEmpty());
            var refuted = Json.list(report.get("refutedCandidates"));
            assertEquals(1, refuted.size(), gate);
            assertEquals(finding.get("claim"), Json.map(refuted.getFirst()).get("claim"));
            assertEquals(Map.of("published", 0, "publishedUnverified", 0, "publishedUnanchored", 0, "refuted", 1,
                    "withheldUnproven", 0, "notVerified", 0), report.get("candidateOutcomes"));
            var check = Json.map(Json.list(Json.map(report.get("verification")).get("batches"))
                    .stream().map(Json::map).flatMap(batch -> Json.list(batch.get("evidenceChecks")).stream())
                    .findFirst().orElseThrow());
            assertEquals("refuted", check.get("semanticOutcome"), gate);
            assertEquals("suppress", check.get("disposition"), gate);
            assertEquals("refuted", check.get("outcome"), gate);
            assertEquals("candidate-checks-complete", Json.map(report.get("verification")).get("status"));
            assertEquals("success", com.prreview.platform.github.service.GitHubCheckPublisher.conclusion(report));
            assertTrue(com.prreview.platform.github.service.GitHubReviewPublisher.summary("b".repeat(40), report, "")
                    .contains("1 refuted"));
        }
    }

    @Test
    void lexicalOverlapAndModelQuotedRuntimeClaimsCannotRefuteCandidates() throws Exception {
        for (String effect : List.of(
                "The impossible date is not returned.",
                "The impossible calendar date is not returned.",
                "Parsing yields a finite timestamp, so the input is considered acceptable.")) {
            var candidate = new java.util.LinkedHashMap<>(finding);
            candidate.put("claim", "An impossible calendar date is accepted and normalized.");
            candidate.put("claimNature", "runtime");
            var verifierDecision = Json.write(Map.of("decisions", List.of(Map.of(
                    "index", 0, "verdict", "disputed",
                    "reason", "Date.parse rejects the value",
                    "claimType", "other", "claimNature", "runtime", "occurrences", List.of(),
                    "runtimeEvidence", List.of(),
                    "counterEvidence", List.of(
                            Map.of("file", "A.java", "line", 2, "column", 1, "text", "Date.parse(value);"),
                            Map.of("file", "A.java", "line", 3, "column", 1, "text", "Number.isFinite(value);")),
                    "causalExplanation", Map.of(
                            "trigger", "The validation regex matches",
                            "executionPath", "Date.parse and Number.isFinite reject invalid input",
                            "effect", effect)))));
            var verifier = new CandidateVerifier(model(primary(List.of(candidate))),
                    model(verifierDecision), 3096);
            verifier.setPublicationGate("recall");
            verifier.setSource(path -> "broken();\nDate.parse(value);\nNumber.isFinite(value);\n");
            var report = run(verifier);
            assertTrue(Json.list(report.get("refutedCandidates")).isEmpty(), effect);
            assertEquals(1, Json.list(report.get("findings")).size(), effect);
            var check = Json.map(Json.list(Json.map(report.get("verification")).get("batches"))
                    .stream().map(Json::map).flatMap(batch -> Json.list(batch.get("evidenceChecks")).stream())
                    .findFirst().orElseThrow());
            assertEquals("unresolved", check.get("semanticOutcome"), effect);
            assertEquals("publish", check.get("disposition"), effect);
            assertEquals("published-unverified", check.get("outcome"), effect);
        }
    }

    @Test
    void unprovenRefutationIsWithheldSilentlyWithoutBlocking() throws Exception {
        for (var counterEvidence : List.<List<?>>of(
                List.of(),
                List.of(Map.of("file", "A.java", "line", 2, "column", 1, "text", "inventedGuard();")),
                List.of(Map.of("file", "A.java", "line", 1, "column", 1, "text", "broken();")),
                List.of(Map.of("file", "A.java", "line", 9, "column", 1, "text", "guardAgainstFailure();")))) {
            var report = Json.object(Json.write(runDisputed(counterEvidence)));
            assertEquals("complete", report.get("status"), counterEvidence.toString());
            assertEquals("analyzed", Json.map(Json.list(report.get("coverage")).getFirst()).get("status"));
            assertTrue(Json.list(report.get("findings")).isEmpty());
            assertTrue(Json.list(report.get("refutedCandidates")).isEmpty());
            assertEquals(1, Json.list(report.get("withheldCandidates")).size());
            assertEquals("success", com.prreview.platform.github.service.GitHubCheckPublisher.conclusion(report));
        }
    }

    @Test
    void refutationAcceptsTrimmedCounterEvidenceButNotTextualUniqueness() throws Exception {
        var trimmed = new CandidateVerifier(model(primary(List.of(finding))), model(dispute(List.of(
                Map.of("file", "A.java", "line", 2, "column", 1, "text", "finally {")))), 3096);
        trimmed.setSource(path -> "broken();\n    } finally {\n");
        trimmed.setFactualCounterevidenceVerifier((candidate, evidence, payload) -> true);
        assertEquals(1, Json.list(run(trimmed).get("refutedCandidates")).size());

        // A unique candidate line does not refute duplicated entities or behavior: it stays unproven.
        var duplicate = new java.util.LinkedHashMap<>(finding);
        duplicate.put("claimType", "multiple_occurrences");
        var verifier = new CandidateVerifier(model(primary(List.of(duplicate))), model(dispute(List.of(
                Map.of("file", "A.java", "line", 1, "column", 1, "text", "broken();")))), 3096);
        verifier.setSource(path -> "broken();\nother();\n");
        var report = run(verifier);
        assertTrue(Json.list(report.get("refutedCandidates")).isEmpty());
        assertEquals(1, Json.list(report.get("withheldCandidates")).size());
        assertEquals("complete", report.get("status"));
        assertTrue(Json.list(report.get("findings")).isEmpty());
    }

    @Test
    void validButIrrelevantQuotationDoesNotEstablishFactualCounterevidence() throws Exception {
        var decision = Json.write(Map.of("decisions", List.of(Map.of(
                "index", 0, "verdict", "disputed", "reason", "The unrelated declaration disproves the claim",
                "claimType", "other", "claimNature", "runtime", "occurrences", List.of(),
                "runtimeEvidence", List.of(),
                "counterEvidence", List.of(Map.of(
                        "file", "A.java", "line", 2, "column", 1, "text", "int harmless = 1;")),
                "causalExplanation", Map.of(
                        "trigger", "The method is called",
                        "executionPath", "An unrelated local declaration executes before the call",
                        "effect", "The defect cannot occur")))));
        var verifier = new CandidateVerifier(model(primary(List.of(finding))), model(decision), 3096);
        verifier.setPublicationGate("recall");
        verifier.setSource(path -> "broken();\nint harmless = 1;\n");
        var report = run(verifier);
        var check = Json.map(Json.list(Json.map(report.get("verification")).get("batches"))
                .stream().map(Json::map).flatMap(batch -> Json.list(batch.get("evidenceChecks")).stream())
                .findFirst().orElseThrow());
        assertEquals("valid", check.get("citationValidity"));
        assertEquals("not-established", check.get("independentlyEstablishedCounterevidence"));
        assertEquals("unresolved", check.get("semanticOutcome"));
        assertEquals("published-unverified", check.get("outcome"));
        assertEquals(1, Json.list(report.get("findings")).size());
    }

    @Test
    void runtimeCandidateReclassifiedAsOtherCannotBypassCausalEvidence() throws Exception {
        for (Map<String, String> causal : List.of(
                Map.of("trigger", "", "executionPath", "", "effect", ""),
                Map.of("trigger", "valid input", "executionPath", "caller invokes changed method",
                        "effect", "wrong result is returned"))) {
            var candidate = new java.util.LinkedHashMap<>(finding);
            candidate.put("claimNature", "runtime");
            var response = Json.write(Map.of("decisions", List.of(Map.of(
                    "index", 0, "verdict", "supported", "reason", "The claim is supported",
                    "claimType", "other", "claimNature", "other", "occurrences", List.of(),
                    "runtimeEvidence", List.of(), "counterEvidence", List.of(),
                    "causalExplanation", causal))));
            var verifier = new CandidateVerifier(model(primary(List.of(candidate))), model(response), 3096);
            verifier.setPublicationGate("recall");
            verifier.setSource(path -> "broken();\ncaller(broken());\n");
            var report = run(verifier);
            var check = Json.map(Json.list(Json.map(report.get("verification")).get("batches"))
                    .stream().map(Json::map).flatMap(batch -> Json.list(batch.get("evidenceChecks")).stream())
                    .findFirst().orElseThrow());
            assertEquals("valid", check.get("structuralEvidenceValidity"));
            assertEquals("unresolved", check.get("semanticOutcome"));
            assertEquals("publish", check.get("disposition"));
            assertEquals("published-unverified", check.get("outcome"));
            assertEquals(1, Json.list(report.get("findings")).size());
        }
    }

    @Test
    void investigationSuppliesPinnedCitationButCannotRefuteWithoutFactualVerification() throws Exception {
        var decisionInputs = new java.util.ArrayList<String>();
        var searched = new java.util.ArrayList<String>();
        String requests = Json.write(Map.of("requests", List.of(
                Map.of("candidate", 0, "question", "Is the call guarded by its caller?", "kind", "search",
                        "literal", "guardAgainstFailure", "file", "", "line", 0),
                Map.of("candidate", 0, "question", "", "kind", "read", "literal", "",
                        "file", "../outside", "line", 1))));
        String disputed = dispute(List.of(
                Map.of("file", "Caller.java", "line", 3, "column", 1, "text", "guardAgainstFailure();")));
        var decider = new ReviewModel() {
            @Override public String name() { return "decider"; }
            @Override public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                decisionInputs.add(input);
                return new ModelGeneration(disputed, 1, 1, 1);
            }
        };
        var verifier = new CandidateVerifier(model(primary(List.of(finding))), decider, 6000);
        verifier.setSource(path -> "broken();\n");
        var tree = new java.util.TreeMap<String, List<String>>(Map.of("Caller.java",
                List.of("void caller() {", "  // unchanged caller", "  guardAgainstFailure();", "  broken();", "}")));
        verifier.setInvestigation(model(requests), literals -> {
            searched.addAll(literals);
            return com.prreview.domain.model.PinnedTreeMatches.search("b".repeat(40), literals, tree, true);
        });
        var report = Json.object(Json.write(run(verifier)));

        // The model request runs first, the invalid path is dropped, and application seeds follow.
        assertEquals(List.of("guardAgainstFailure", "broken"), searched);
        var payload = Json.object(decisionInputs.getFirst());
        var first = Json.map(Json.list(payload.get("pinnedInvestigation")).getFirst());
        assertEquals("guardAgainstFailure", first.get("search"));
        assertEquals(true, first.get("indexComplete"));
        assertTrue(Json.write(first.get("results")).contains("3:   guardAgainstFailure();"));
        // The lookup validates the quotation's provenance, not the model's claim that it disproves the defect.
        assertTrue(Json.list(report.get("refutedCandidates")).isEmpty());
        assertEquals(1, Json.list(report.get("withheldCandidates")).size());
        var decision = Json.map(Json.list(Json.map(report.get("verification")).get("batches"))
                .stream().map(Json::map).flatMap(batch -> Json.list(batch.get("evidenceChecks")).stream())
                .findFirst().orElseThrow());
        assertEquals("unresolved", decision.get("semanticOutcome"));
        var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
        assertEquals(2, Json.list(batch.get("investigation")).size());

        var blind = new CandidateVerifier(model(primary(List.of(finding))), model(disputed), 6000);
        blind.setSource(path -> "broken();\n");
        var unverified = Json.object(Json.write(run(blind)));
        assertTrue(Json.list(unverified.get("refutedCandidates")).isEmpty());
        assertEquals(1, Json.list(unverified.get("withheldCandidates")).size());
    }

    @Test
    void investigationKeepsRoomForLookupsWhenSameFileContextWouldFillTheBudget() throws Exception {
        var inputs = new java.util.ArrayList<String>();
        String uncertain = decision("uncertain");
        var decider = new ReviewModel() {
            @Override public String name() { return "decider"; }
            @Override public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                inputs.add(input);
                return new ModelGeneration(uncertain, 1, 1, 1);
            }
        };
        // The complete file fits the budget alone but would leave no room for the caller lookups.
        String file = "broken();\n" + "// filler line of unchanged code\n".repeat(400);
        var verifier = new CandidateVerifier(model(primary(List.of(finding))), decider, 16_000);
        verifier.setSource(path -> file);
        String caller = "caller(broken()); // " + "x".repeat(1800);
        var tree = new java.util.TreeMap<String, List<String>>(Map.of(
                "Caller.java", List.of(caller), "Other.java", List.of(caller)));
        verifier.setInvestigation(model(Json.write(Map.of("requests", List.of()))),
                literals -> com.prreview.domain.model.PinnedTreeMatches.search("b".repeat(40), literals, tree, true));
        run(verifier);

        var payload = Json.object(inputs.getFirst());
        assertTrue(inputs.getFirst().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 16_000);
        var lookup = Json.map(Json.list(payload.get("pinnedInvestigation")).getFirst());
        assertEquals("broken", lookup.get("search"));
        assertEquals(2, Json.list(lookup.get("results")).size());
        // The candidate location stays visible even though the whole file no longer is.
        var head = Json.map(Json.map(payload.get("pinnedHeadContext")).get("A.java"));
        assertEquals(false, head.get("complete"));
        assertTrue(head.get("locations").toString().contains("1: broken();"));
    }

    @Test
    void evidenceGateRequiresIndependentPinnedEvidenceInsteadOfMatchingLabels() throws Exception {
        java.util.function.Function<List<?>, String> supported = evidence -> {
            try {
                return Json.write(Map.of("decisions", List.of(Map.of(
                        "index", 0, "verdict", "supported", "reason", "The caller depends on the previous result",
                        "claimType", "other", "claimNature", "runtime", "occurrences", List.of(),
                        "runtimeEvidence", evidence, "counterEvidence", List.of(),
                        "causalExplanation", Map.of("trigger", "a valid input",
                                "executionPath", "caller() invokes broken()", "effect", "the wrong result is returned")))));
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        };
        var independent = List.of(location(2, 1, "caller(broken());"));
        for (String gate : List.of("agreement", "evidence")) {
            // The primary labelled the claim other/other and the verifier runtime: labels disagree.
            var verifier = new CandidateVerifier(model(primary(List.of(finding))),
                    model(supported.apply(independent)), 3096);
            verifier.setSource(path -> "broken();\ncaller(broken());\n");
            verifier.setPublicationGate(gate);
            var report = run(verifier);
            assertEquals(1, Json.list(report.get("findings")).size(), gate);
            var check = Json.map(Json.list(Json.map(report.get("verification")).get("batches"))
                    .stream().map(Json::map).flatMap(batch -> Json.list(batch.get("evidenceChecks")).stream())
                    .findFirst().orElseThrow());
            assertEquals("supported", check.get("semanticOutcome"), gate);
            assertEquals("verified", check.get("status"), gate);
            assertEquals("publish", check.get("disposition"), gate);
            assertEquals("published", check.get("outcome"), gate);
        }
        for (var evidence : List.<List<?>>of(List.of(), List.of(location(1, 1, "broken();")),
                List.of(location(2, 1, "invented();")))) {
            var verifier = new CandidateVerifier(model(primary(List.of(finding))),
                    model(supported.apply(evidence)), 3096);
            verifier.setSource(path -> "broken();\ncaller(broken());\n");
            verifier.setPublicationGate("evidence");
            var report = run(verifier);
            assertTrue(Json.list(report.get("findings")).isEmpty(), evidence.toString());
            assertEquals(1, Json.list(report.get("withheldCandidates")).size());
            assertEquals("complete", report.get("status"));
        }
    }

    @Test
    void recallGatePublishesUnprovenCandidatesAndSurvivesVerifierFailure() throws Exception {
        var uncertain = new CandidateVerifier(model(primary(List.of(finding))), model(decision("uncertain")), 3096);
        uncertain.setPublicationGate("recall");
        var report = run(uncertain);
        assertEquals(1, Json.list(report.get("findings")).size());
        assertTrue(Json.list(report.get("withheldCandidates")).isEmpty());
        assertEquals(1, Json.map(report.get("candidateOutcomes")).get("publishedUnverified"));
        assertEquals("complete", report.get("status"));
        var unresolved = Json.map(Json.list(Json.map(report.get("verification")).get("batches"))
                .stream().map(Json::map).flatMap(batch -> Json.list(batch.get("evidenceChecks")).stream())
                .findFirst().orElseThrow());
        assertEquals("unresolved", unresolved.get("semanticOutcome"));
        assertEquals("unresolved", unresolved.get("status"));
        assertEquals("publish", unresolved.get("disposition"));

        var failing = new ReviewModel() {
            @Override public String name() { return "failing"; }
            @Override public ModelGeneration generate(String system, String input, Map<String, Object> schema)
                    throws Exception {
                throw new java.io.IOException("verifier unavailable");
            }
        };
        var broken = new CandidateVerifier(model(primary(List.of(finding))), failing, 3096);
        broken.setPublicationGate("recall");
        report = run(broken);
        assertEquals(1, Json.list(report.get("findings")).size());
        assertEquals("complete", report.get("status"));
        var unavailable = Json.map(Json.list(Json.map(report.get("verification")).get("batches"))
                .stream().map(Json::map).flatMap(batch -> Json.list(batch.get("evidenceChecks")).stream())
                .findFirst().orElseThrow());
        assertEquals("unavailable", unavailable.get("semanticOutcome"));
        assertEquals("unavailable", unavailable.get("status"));
        assertEquals("publish", unavailable.get("disposition"));
        assertEquals("published-unverified", unavailable.get("outcome"));

        var strict = new CandidateVerifier(model(primary(List.of(finding))), failing, 3096);
        assertTrue(Json.list(run(strict).get("findings")).isEmpty());

        // A claim whose quotation never matches the diff is listed in the summary instead of being lost.
        var invalid = new java.util.LinkedHashMap<>(finding);
        invalid.put("evidence", "not in the patch();");
        var unanchored = new CandidateVerifier(model(primary(List.of(invalid))), failing, 3096);
        unanchored.setPublicationGate("recall");
        report = run(unanchored);
        assertEquals("complete", report.get("status"));
        var listed = Json.list(report.get("unanchoredCandidates"));
        assertEquals(1, listed.size());
        assertEquals(finding.get("claim"), Json.map(listed.getFirst()).get("claim"));
        assertEquals("HIGH", Json.map(listed.getFirst()).get("severity"));
        var checkReport = new java.util.LinkedHashMap<>(report);
        checkReport.put("current", true);
        assertEquals("failure", com.prreview.platform.github.service.GitHubCheckPublisher.conclusion(checkReport));
        String body = com.prreview.platform.github.service.GitHubReviewPublisher.summary("b".repeat(40), report, "");
        assertTrue(body.contains("Findings without a verified diff line (1)"));
        assertTrue(body.contains("Changes recommended"));
    }

    @Test
    void invalidPrimaryEvidenceGetsExactlyOneStructuredRetry() throws Exception {
        var invalid = new java.util.LinkedHashMap<>(finding);
        invalid.put("evidence", "not in the patch();");
        var calls = new AtomicInteger();
        var systems = new java.util.ArrayList<String>();
        String bad = primary(List.of(invalid)), clean = primary(List.of());
        var recovering = new ReviewModel() {
            @Override public String name() { return "recovering"; }
            @Override public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                systems.add(system);
                return new ModelGeneration(calls.getAndIncrement() == 0 ? bad : clean, 1, 10, 5);
            }
        };
        var report = run(new CandidateVerifier(recovering, model(decision("supported")), 3096));
        assertEquals(2, calls.get());
        assertTrue(systems.get(1).contains("YOUR PREVIOUS RESPONSE FOR THIS SAME INPUT WAS REJECTED"));
        assertEquals("partial", report.get("status"));
        assertEquals(1, Json.list(report.get("candidateLifecycle")).size());
        assertEquals("unresolved-repair", Json.map(Json.list(report.get("candidateLifecycle")).getFirst()).get("status"));
        var batches = Json.list(Json.map(report.get("verification")).get("batches"));
        assertEquals(1, batches.size());
        assertEquals("invalid-primary-evidence",
                Json.map(Json.map(batches.getFirst()).get("retry")).get("previousStatus"));

        calls.set(0);
        var stubborn = new ReviewModel() {
            @Override public String name() { return "stubborn"; }
            @Override public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                calls.incrementAndGet();
                return new ModelGeneration(bad, 1, 10, 5);
            }
        };
        var failed = Json.object(Json.write(run(new CandidateVerifier(stubborn, model(decision("supported")), 3096))));
        assertEquals(2, calls.get());
        assertEquals("partial", failed.get("status"));
        assertTrue(Json.list(failed.get("findings")).isEmpty());
        assertEquals("partial", Json.map(Json.list(failed.get("coverage")).getFirst()).get("status"));
        assertEquals("invalid-primary-withheld",
                Json.map(Json.list(Json.map(failed.get("verification")).get("batches")).getFirst()).get("status"));
    }

    @Test
    void agreementPreservesFindingAndIncludesBothCallsInUsage() throws Exception {
        var verifier = new CandidateVerifier(model(primary(List.of(finding))),
                model(supportedDecision(0, location(2, 1, "caller(broken());"))), 3096);
        verifier.setSource(path -> "broken();\ncaller(broken());\n");
        var report = run(verifier);
        assertEquals("complete", report.get("status"));
        assertEquals(1, Json.list(report.get("findings")).size());
        assertEquals(20L, Json.map(report.get("usage")).get("promptTokens"));
        assertEquals("review-calibrated-v2+claim-classification-v1", report.get("promptVersion"));
        var verification = Json.map(report.get("verification"));
        assertEquals("claim-classification-v1", verification.get("primaryClassificationVersion"));
        assertEquals("candidate-verifier-v1", verification.get("promptVersion"));
        assertEquals("candidate-verification-v3", verification.get("contractVersion"));
    }

    @Test
    void missingObjectiveClaimCannotBeAcceptedOrSentToVerifier() throws Exception {
        var missingClaim = new java.util.LinkedHashMap<>(finding);
        missingClaim.remove("claim");
        var verifier =
                new ReviewModel() {
                    @Override
                    public String name() {
                        return "must-not-run";
                    }

                    @Override
                    public ModelGeneration generate(
                            String system, String input, Map<String, Object> schema) {
                        fail("A candidate without an objective claim must not reach verification");
                        return null;
                    }
                };
        var report =
                run(
                        new CandidateVerifier(
                                model(primary(List.of(missingClaim))), verifier, 3096));

        assertEquals("partial", report.get("status"));
        assertTrue(Json.list(report.get("findings")).isEmpty());
        var batch =
                Json.map(
                        Json.list(Json.map(report.get("verification")).get("batches"))
                                .getFirst());
        assertEquals("invalid-primary-withheld", batch.get("status"));
    }

    @Test
    void disagreementIsVisibleAndCannotBecomeACleanZeroFindingReview() throws Exception {
        for (String verdict : List.of("disputed", "uncertain")) {
            var verifier = new CandidateVerifier(model(primary(List.of(finding))),
                    model(dispute(List.of())), 3096);
            if (verdict.equals("uncertain"))
                verifier = new CandidateVerifier(model(primary(List.of(finding))),
                        model(decision(verdict)), 3096);
            verifier.setSource(path -> "broken();\nguardAgainstFailure();\n");
            var report = run(verifier);
            assertEquals("complete", report.get("status"));
            assertEquals(0, Json.list(report.get("findings")).size());
            var batch =
                    Json.map(
                            Json.list(Json.map(report.get("verification")).get("batches"))
                                    .getFirst());
            assertEquals(1, Json.list(batch.get("primaryFindings")).size());
            var normalized = Json.object(Json.write(report));
            assertEquals("resolved", batch.get("status"));
            assertEquals("analyzed", Json.map(Json.list(normalized.get("coverage")).getFirst()).get("status"));
            assertEquals(1, Json.list(normalized.get("withheldCandidates")).size());
        }
    }

    @Test
    void malformedMissingOrExtraDecisionsCannotApproveAReview() throws Exception {
        var expected = List.of("Invalid verifier root", "Missing verifier decisions", "Invalid verifier decision");
        var results = List.of(
                "{}",
                "{\"decisions\":[]}",
                "{\"decisions\":[{\"index\":0,\"verdict\":\"supported\",\"reason\":\"ok\",\"extra\":true}]}");
        for (int i = 0; i < results.size(); i++) {
            var report =
                    run(
                            new CandidateVerifier(
                                    model(primary(List.of(finding))), model(results.get(i)), 3096));
            assertEquals("partial", report.get("status"));
            assertEquals(0, Json.list(report.get("findings")).size());
            var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
            assertEquals("Verifier response could not be validated: " + expected.get(i), batch.get("failureDetail"));
        }
    }

    @Test
    void verifierHasNoNewFindingChannelAndGetsTheSameImmutableChange() throws Exception {
        var seen = new AtomicInteger();
        var verifier =
                new ReviewModel() {
                    @Override
                    public String name() {
                        return "verifier";
                    }

                    @Override
                    public ModelGeneration generate(
                            String system, String input, Map<String, Object> schema)
                            throws Exception {
                        var payload = Json.object(input);
                        var change = Json.map(payload.get("change"));
                        assertEquals("b".repeat(40), change.get("headSha"));
                        assertEquals(
                                PATCH,
                                Json.map(Json.list(change.get("files")).getFirst()).get("patch"));
                        var blindCandidate = Json.map(Json.list(payload.get("candidates")).getFirst());
                        assertEquals(
                                Set.of("file", "line", "evidence", "claim", "evidenceSide"),
                                blindCandidate.keySet());
                        assertEquals(
                                "Calling the changed method with a valid input returns the wrong result.",
                                blindCandidate.get("claim"));
                        assertFalse(input.contains("Concrete failure"));
                        assertTrue(system.contains("Try to falsify the claim"));
                        assertEquals(CandidateVerifier.SCHEMA, schema);
                        seen.incrementAndGet();
                        return new ModelGeneration(decision("supported"), 1, 10, 5);
                    }
                };
        assertEquals(
                "complete",
                run(new CandidateVerifier(model(primary(List.of(finding))), verifier, 3096))
                        .get("status"));
        assertEquals(1, seen.get());
    }

    @Test
    void noCandidatesSkipsTheVerifierAndOversizedVerificationStaysVisible() throws Exception {
        var forbidden =
                new ReviewModel() {
                    @Override
                    public String name() {
                        return "must-not-run";
                    }

                    @Override
                    public ModelGeneration generate(
                            String system, String input, Map<String, Object> schema) {
                        fail("Verifier must not be called");
                        return null;
                    }
                };
        assertEquals(
                "complete",
                run(new CandidateVerifier(model(primary(List.of())), forbidden, 3096))
                        .get("status"));
        assertEquals(
                "partial",
                run(new CandidateVerifier(model(primary(List.of(finding))), forbidden, 10))
                        .get("status"));
    }

    private Map<String, Object> location(int line, int column, String text) {
        return Map.of("file", "A.java", "line", line, "column", column, "text", text);
    }

    private Map<String, Object> checkStructured(
            String content, String evidence, String primaryType, String verifierType,
            List<?> occurrences, List<?> runtimeEvidence, String causal, int budget) throws Exception {
        return checkStructured(content, evidence,
                primaryType.equals("multiple_occurrences") ? primaryType : "other",
                List.of("runtime", "test_assertion_change").contains(primaryType) ? primaryType : "other",
                verifierType.equals("multiple_occurrences") ? verifierType : "other",
                List.of("runtime", "test_assertion_change").contains(verifierType) ? verifierType : "other",
                occurrences, runtimeEvidence, causal, budget);
    }

    private Map<String, Object> checkStructured(
            String content, String evidence, String primaryType, String primaryNature,
            String verifierType, String verifierNature, List<?> occurrences,
            List<?> runtimeEvidence, String causal, int budget) throws Exception {
        var candidate = new java.util.LinkedHashMap<>(finding);
        candidate.put("evidence", evidence);
        candidate.put("claimType", primaryType);
        candidate.put("claimNature", primaryNature);
        var response = Map.of("decisions", List.of(Map.of(
                "index", 0, "verdict", "supported", "reason", "checked",
                "claimType", verifierType, "claimNature", verifierNature,
                "occurrences", occurrences,
                "runtimeEvidence", runtimeEvidence, "causalExplanation", Map.of(
                        "trigger", causal, "executionPath", causal, "effect", causal))));
        var verifier = new CandidateVerifier(model(primary(List.of(candidate))), model(Json.write(response)), budget);
        verifier.setSource(path -> content);
        String context = Json.write(Map.of("files", List.of(Map.of(
                "path", "A.java", "patch", "@@ -0,0 +1 @@\n+" + evidence))));
        var generated = verifier.generate("review", context, ReviewEngine.SCHEMA);
        var report = new java.util.LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("findings", Json.object(generated.content()).get("findings"));
        report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed")));
        report.put("fileReviews", Map.of());
        report.put("warnings", new java.util.ArrayList<String>());
        verifier.annotate(report);
        return report;
    }

    @Test
    void multipleOccurrencesRequireDistinctVisiblePinnedMatches() throws Exception {
        var first = location(1, 1, "broken();");
        var second = location(2, 1, "broken();");
        var supported = checkStructured("broken();\nbroken();", "broken();",
                "multiple_occurrences", "multiple_occurrences", List.of(first, second), List.of(), "", 4000);
        assertEquals("complete", supported.get("status"));
        assertEquals(1, Json.list(supported.get("findings")).size());
        for (var locations : List.of(
                List.of(first, second),
                List.of(first, first),
                List.of(first, location(1, 2, "roken")),
                List.of(first, location(2, 1, "fabricated")),
                List.of(first))) {
            var report = checkStructured("broken();", "broken();", "multiple_occurrences",
                    "multiple_occurrences", locations, List.of(), "", 4000);
            assertEquals("complete", report.get("status"));
            assertTrue(Json.list(report.get("findings")).isEmpty());
            var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
            assertEquals(1, Json.list(batch.get("primaryFindings")).size());
            assertEquals("resolved", batch.get("status"));
        }
        var sameLine = checkStructured("broken(); broken();", "broken(); broken();",
                "multiple_occurrences", "multiple_occurrences",
                List.of(location(1, 1, "broken(); broken();"),
                        location(1, 1, "broken(); broken();")), List.of(), "", 4000);
        assertEquals("complete", sameLine.get("status"));
        assertTrue(Json.list(sameLine.get("findings")).isEmpty());
    }

    @Test
    void multipleOccurrencesRejectRepeatedPunctuationAndSubstrings() throws Exception {
        for (var report : List.of(
                checkStructured("a:b:c", "a:b:c", "multiple_occurrences", "multiple_occurrences",
                        List.of(location(1, 2, ":"), location(1, 4, ":")), List.of(), "", 4000),
                checkStructured("broken();\nbroken();", "broken();", "multiple_occurrences", "multiple_occurrences",
                        List.of(location(1, 1, "broken"), location(2, 1, "broken")), List.of(), "", 4000),
                checkStructured("  broken();\n  broken();", "broken();", "multiple_occurrences", "multiple_occurrences",
                        List.of(location(1, 1, "  broken();"), location(2, 1, "  broken();")), List.of(), "", 4000),
                checkStructured("broken();\nbroken();\nbroken();", "broken();", "multiple_occurrences", "multiple_occurrences",
                        List.of(location(2, 1, "broken();"), location(3, 1, "broken();")), List.of(), "", 4000),
                checkStructured("broken();\nother();", "broken();", "multiple_occurrences", "multiple_occurrences",
                        List.of(location(1, 1, "broken();"), location(2, 1, "other();")), List.of(), "", 4000))) {
            assertEquals("complete", report.get("status"));
            assertTrue(Json.list(report.get("findings")).isEmpty());
            var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
            var check = Json.map(Json.list(batch.get("evidenceChecks")).getFirst());
            assertEquals("unresolved", check.get("status"));
            assertEquals("invalid", check.get("semanticEvidenceValidity"));
            assertEquals("multiple-occurrence-evidence-unverified", check.get("evidenceStatus"));
        }
    }

    @Test
    void fullLinesMayDifferOnlyInIndentationAndCrLfIsASeparator() throws Exception {
        var report = checkStructured("broken();\r\n  broken();\r\n", "broken();",
                "multiple_occurrences", "multiple_occurrences",
                List.of(location(2, 1, "  broken();"), location(1, 1, "broken();")),
                List.of(), "", 4000);
        assertEquals("complete", report.get("status"));
        assertEquals(1, Json.list(report.get("findings")).size());
    }

    @Test
    void hiddenOccurrenceInTruncatedContextCannotBeUsedAsProof() throws Exception {
        String content = "[\n" + "// filler\n".repeat(400) + "[\n";
        var report = checkStructured(content, "[", "multiple_occurrences", "multiple_occurrences",
                List.of(location(1, 1, "["), location(402, 1, "[")), List.of(), "", 2000);
        assertEquals("complete", report.get("status"));
        assertTrue(Json.list(report.get("findings")).isEmpty());
    }

    @Test
    void runtimeClaimsNeedAgreementAndPinnedCausalEvidence() throws Exception {
        var evidence = List.of(location(2, 1, "caller(broken());"));
        for (var report : List.of(
                checkStructured("broken();", "broken();", "runtime", "runtime", List.of(), List.of(), "", 4000),
                checkStructured("broken();", "broken();", "runtime", "runtime", List.of(), evidence, "", 4000),
                checkStructured("broken();", "broken();", "runtime", "test_assertion_change", List.of(), evidence, "failure", 4000),
                checkStructured("broken();", "broken();", "test_assertion_change", "test_assertion_change", List.of(), List.of(), "", 4000),
                checkStructured("broken();", "broken();", "runtime", "runtime", List.of(),
                        List.of(location(1, 1, "removed assertion")), "failure", 4000))) {
            assertEquals("complete", report.get("status"));
            assertTrue(Json.list(report.get("findings")).isEmpty());
        }
        var supported = checkStructured("broken();\ncaller(broken());", "broken();", "runtime", "runtime",
                List.of(), evidence, "A call reaches broken() and returns a wrong result.", 4000);
        assertEquals("complete", supported.get("status"));
        assertEquals(1, Json.list(supported.get("findings")).size());
        var echoedOccurrence = checkStructured("broken();\ncaller(broken());", "broken();", "runtime", "runtime",
                evidence, List.of(location(1, 1, "broken();")),
                "A call reaches broken() and returns a wrong result.", 4000);
        assertTrue(Json.list(echoedOccurrence.get("findings")).isEmpty());
        var occurrenceAsProof = checkStructured("broken();\ncaller(broken());", "broken();", "runtime", "runtime",
                evidence, List.of(), "A call reaches broken() and returns a wrong result.", 4000);
        assertTrue(Json.list(occurrenceAsProof.get("findings")).isEmpty());
    }

    @Test
    void runtimeEvidenceWithWrongCoordinatesIsRepairedOnlyToOneVisiblePinnedLine() throws Exception {
        String causal = "A call reaches broken() and returns a wrong result.";
        var wrongColumn = checkStructured("broken();\n  other(value);", "broken();", "runtime", "runtime",
                List.of(), List.of(location(2, 1, "other(value);")), causal, 4000);
        assertEquals(1, Json.list(wrongColumn.get("findings")).size());
        var wrongLine = checkStructured("broken();\nother(value);", "broken();", "runtime", "runtime",
                List.of(), List.of(location(9, 1, "other(value);")), causal, 4000);
        assertEquals(1, Json.list(wrongLine.get("findings")).size());
        for (var report : List.of(
                checkStructured("broken();\nduplicate();\nduplicate();", "broken();", "runtime", "runtime",
                        List.of(), List.of(location(9, 1, "duplicate();")), causal, 4000),
                checkStructured("broken();\nother();", "broken();", "runtime", "runtime",
                        List.of(), List.of(location(9, 1, "invented(value);")), causal, 4000),
                checkStructured("broken();\nok();", "broken();", "runtime", "runtime",
                        List.of(), List.of(location(9, 1, "ok();")), causal, 4000))) {
            assertTrue(Json.list(report.get("findings")).isEmpty());
            var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
            var check = Json.map(Json.list(batch.get("evidenceChecks")).getFirst());
            assertEquals("unresolved", check.get("status"));
            assertEquals("invalid", check.get("semanticEvidenceValidity"));
            assertEquals("independent-evidence-unverified", check.get("evidenceStatus"));
        }
    }

    @Test
    void runtimeMultipleOccurrenceClaimsMustMeetBothEvidenceRequirements() throws Exception {
        var occurrences = List.of(location(1, 1, "broken();"), location(2, 1, "broken();"));
        var missingRuntime = checkStructured("broken();\nbroken();", "broken();",
                "multiple_occurrences", "runtime", "multiple_occurrences", "runtime",
                occurrences, List.of(), "trigger and effect", 4000);
        assertEquals("complete", missingRuntime.get("status"));
        assertTrue(Json.list(missingRuntime.get("findings")).isEmpty());
        var supported = checkStructured("broken();\nbroken();\ncaller(broken());", "broken();",
                "multiple_occurrences", "runtime", "multiple_occurrences", "runtime",
                occurrences, List.of(location(3, 1, "caller(broken());")), "trigger and effect", 4000);
        assertEquals("complete", supported.get("status"));
    }

    @Test
    void missingPrimaryClassificationIsRetainedAndWithheld() throws Exception {
        String unclassified = Json.write(Map.of("summary", "Review", "findings", List.of(finding)));
        var report = run(new CandidateVerifier(model(unclassified), model(decision("supported")), 3096));
        assertEquals("partial", report.get("status"));
        assertTrue(Json.list(report.get("findings")).isEmpty());
        var batch = Json.map(Json.list(Json.map(report.get("verification")).get("batches")).getFirst());
        assertEquals("invalid-primary-withheld", batch.get("status"));
        assertEquals(1, Json.list(batch.get("primaryFindings")).size());
    }

    private record RepairResult(Map<String, Object> report, int verifierCalls) {}

    private RepairResult checkRepair(
            String patch, String head, String path, int line, String evidence,
            boolean sourceAvailable, String verdict) throws Exception {
        var candidate = new java.util.LinkedHashMap<>(finding);
        candidate.put("file", path);
        candidate.put("line", line);
        candidate.put("evidence", evidence);
        var calls = new AtomicInteger();
        var verifier = new ReviewModel() {
            public String name() { return "checking-repair"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema)
                    throws Exception {
                calls.incrementAndGet();
                var blind = Json.map(Json.list(Json.object(input).get("candidates")).getFirst());
                assertEquals(2, blind.get("line"));
                assertEquals(evidence, blind.get("evidence"));
                return new ModelGeneration(decision(verdict), 1, 1, 1);
            }
        };
        var model = new CandidateVerifier(model(primary(List.of(candidate))), verifier, 4000);
        if (sourceAvailable) model.setSource(ignored -> {
            if (head == null) throw new java.io.IOException("Unavailable head");
            return head;
        });
        String context = Json.write(Map.of("files", List.of(Map.of("path", "A.java", "patch", patch))));
        var result = model.generate("review", context, ReviewEngine.SCHEMA);
        var report = new java.util.LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("findings", Json.object(result.content()).get("findings"));
        report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed")));
        report.put("fileReviews", Map.of());
        report.put("warnings", new java.util.ArrayList<String>());
        model.annotate(report);
        return new RepairResult(report, calls.get());
    }

    @Test
    void repairsOnlyUniqueExactAddedLineWithoutPromotingUnsupportedClaims() throws Exception {
        String patch = "@@ -0,0 +1,2 @@\n+other();\n+broken();";
        var result = checkRepair(patch, "other();\nbroken();", "A.java", 33, "broken();", true, "supported");
        assertEquals(1, result.verifierCalls());
        assertEquals("complete", result.report().get("status"));
        assertTrue(Json.list(result.report().get("findings")).isEmpty());
        assertEquals(2, Json.map(Json.list(result.report().get("withheldCandidates")).getFirst()).get("line"));
        var batch = Json.map(Json.list(Json.map(result.report().get("verification")).get("batches")).getFirst());
        assertEquals(33, Json.map(Json.list(batch.get("primaryFindings")).getFirst()).get("line"));
        var repair = Json.map(Json.list(batch.get("coordinateRepairs")).getFirst());
        assertEquals(33L, repair.get("originalLine"));
        assertEquals(2, repair.get("correctedLine"));
        assertEquals("A.java", repair.get("file"));

        var disputed = checkRepair(patch, "other();\nbroken();", "A.java", 33, "broken();", true, "disputed");
        assertEquals(1, disputed.verifierCalls());
        assertEquals("complete", disputed.report().get("status"));
        assertTrue(Json.list(disputed.report().get("findings")).isEmpty());
    }

    @Test
    void unsafeCoordinateRepairsRemainPartialAndNeverReachVerifier() throws Exception {
        String patch = "@@ -0,0 +1,2 @@\n+other();\n+broken();";
        for (var result : List.of(
                checkRepair(patch, "other();\nbroken();", "A.java", 33, "broken();", false, "supported"),
                checkRepair(patch, "other();\n  broken();", "A.java", 33, "broken();", true, "supported"),
                checkRepair("@@ -0,0 +1,2 @@\n+other();\n+  broken();",
                        "other();\n  broken();", "A.java", 33, "broken();", true, "supported"),
                checkRepair(patch, "other();\nmissing();", "A.java", 33, "broken();", true, "supported"),
                checkRepair(patch, "other();\nbroken();\nunchanged();\nbroken();", "A.java", 33, "broken();", true, "supported"),
                checkRepair(patch, null, "A.java", 33, "broken();", true, "supported"),
                checkRepair("@@ -0,0 +1,2 @@\n+broken();\n+broken();", "broken();\nbroken();", "A.java", 33, "broken();", true, "supported"),
                checkRepair(patch, "other();\nbroken();", "A.java", 33, "broken", true, "supported"),
                checkRepair("@@ -0,0 +1,2 @@\n+broken();\n+broken", "broken();\nbroken", "A.java", 1, "broken", true, "supported"),
                checkRepair(patch, "other();\nbroken();", "A.java", 33, "missing();", true, "supported"),
                checkRepair(patch, "other();\nbroken();", "Other.java", 33, "broken();", true, "supported"),
                checkRepair(patch, "other();\nbroken();", "A.java", 0, "broken();", true, "supported"))) {
            assertEquals(0, result.verifierCalls());
            assertTrue(Json.list(result.report().get("findings")).isEmpty());
            var batch = Json.map(Json.list(Json.map(result.report().get("verification")).get("batches")).getFirst());
            assertNotNull(batch.get("failureDetail"));
        }
    }

    @Test
    void githubWhitespaceMatchesMustAlsoBeUniqueInsideSelectedSegment() throws Exception {
        var candidate = new java.util.LinkedHashMap<>(finding);
        candidate.put("line", 33);
        var verifier = new ReviewModel() {
            public String name() { return "must-not-run"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                fail("Ambiguous selected lines must not reach verification");
                return null;
            }
        };
        var model = new CandidateVerifier(model(primary(List.of(candidate))), verifier, 4000);
        model.setSource(path -> "broken();\n  broken();",
                (path, line, radius) -> { throw new java.io.IOException(); },
                (path, line, original, literal, evidence) -> {
                    fail("Ambiguous selected lines must not reach the proof provider");
                    return false;
                }, List.of(), List.of("A.java"));
        String context = Json.write(Map.of("files", List.of(Map.of("path", "A.java",
                "patch", "@@ -0,0 +1,2 @@\n+broken();\n+  broken();"))));
        var result = model.generate("review", context, ReviewEngine.SCHEMA);
        assertTrue(Json.list(Json.object(result.content()).get("findings")).isEmpty());
        var report = new java.util.LinkedHashMap<String, Object>();
        report.put("status", "complete");
        report.put("findings", List.of());
        report.put("coverage", List.of(Map.of("file", "A.java", "status", "analyzed")));
        report.put("fileReviews", Map.of());
        report.put("warnings", new java.util.ArrayList<String>());
        model.annotate(report);
        assertEquals("partial", report.get("status"));
        assertTrue(Json.list(report.get("findings")).isEmpty());
    }

    @Test
    void legacyCoordinateRepairKeepsLiteralUniquenessSemantics() throws Exception {
        var result = checkRepair("@@ -0,0 +1,2 @@\n+other();\n+broken();",
                "other();\nbroken();\n  broken();", "A.java", 33, "broken();", true, "supported");
        assertEquals(1, result.verifierCalls());
        assertEquals("complete", result.report().get("status"));
    }

    @Test
    void githubWhitespaceRepairRejectsMultilineEvidence() throws Exception {
        var candidate = new java.util.LinkedHashMap<>(finding);
        candidate.put("line", 33);
        candidate.put("evidence", "\nbroken();\n");
        var verifier = new ReviewModel() {
            public String name() { return "must-not-run"; }
            public ModelGeneration generate(String system, String input, Map<String, Object> schema) {
                fail("Multiline evidence must not reach verification");
                return null;
            }
        };
        var model = new CandidateVerifier(model(primary(List.of(candidate))), verifier, 4000);
        model.setSource(path -> "other();\nbroken();",
                (path, line, radius) -> { throw new java.io.IOException(); },
                (path, line, original, literal, evidence) -> {
                    fail("Multiline evidence must not reach the proof provider");
                    return false;
                }, List.of(), List.of("A.java"));
        String context = Json.write(Map.of("files", List.of(Map.of("path", "A.java",
                "patch", "@@ -0,0 +1,2 @@\n+other();\n+broken();"))));
        assertTrue(Json.list(Json.object(model.generate("review", context, ReviewEngine.SCHEMA)
                .content()).get("findings")).isEmpty());
    }

    @Test
    void nonuniqueHeadRetainsOriginalAndAuditedProposedCoordinate() throws Exception {
        var result = checkRepair("@@ -0,0 +1,2 @@\n+other();\n+broken();",
                "other();\nbroken();\nunchanged();\nbroken();",
                "A.java", 33, "broken();", true, "supported");
        assertEquals(0, result.verifierCalls());
        assertEquals("partial", result.report().get("status"));
        assertTrue(Json.list(result.report().get("findings")).isEmpty());
        var batch = Json.map(Json.list(Json.map(result.report().get("verification")).get("batches")).getFirst());
        assertEquals("invalid-primary-withheld", batch.get("status"));
        assertEquals(33, Json.map(Json.list(batch.get("primaryFindings")).getFirst()).get("line"));
        assertEquals(2, Json.map(Json.list(batch.get("coordinateRepairs")).getFirst()).get("correctedLine"));
        assertEquals("Repaired evidence is absent, mismatched, or nonunique in pinned head", batch.get("failureDetail"));
    }

    @Test
    void externalPolicyIsCheckedBeforeAnyProviderRequest() {
        assertThrows(
                SecurityException.class,
                () -> ReviewService.authorizeExternal(Map.of(), "github", "owner/public"));
        var policy =
                Map.of(
                        "EXTERNAL_INFERENCE_ENABLED",
                        "true",
                        "EXTERNAL_ALLOWED_REPOSITORIES",
                        "github:owner/public");
        assertDoesNotThrow(() -> ReviewService.authorizeExternal(policy, "github", "owner/public"));
        assertThrows(
                SecurityException.class,
                () -> ReviewService.authorizeExternal(policy, "github", "owner/private"));
        assertThrows(
                SecurityException.class,
                () -> ReviewService.authorizeExternal(policy, "gitlab", "owner/public"));
        assertThrows(
                SecurityException.class,
                () ->
                        new ReviewService(
                                Map.of("MODEL_PROVIDER", "openai"), "github", "owner/public"));
        assertThrows(
                SecurityException.class,
                () ->
                        new ReviewService(
                                Map.of("REVIEW_MODE", "verified", "VERIFIER_PROVIDER", "openai"),
                                "github",
                                "owner/public"));
    }
}
