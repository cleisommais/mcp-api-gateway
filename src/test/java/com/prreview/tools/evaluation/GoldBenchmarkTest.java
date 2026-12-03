package com.prreview.tools.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GoldBenchmarkTest {
    @Test
    void scoresDefectIdentityAndStageContributionWithoutMatchingWording() {
        var testCase = Map.<String, Object>ofEntries(
                Map.entry("caseId", "cross-file"),
                Map.entry("partition", "smoke"),
                Map.entry("expectedDefectIds", List.of("G-1", "G-2")),
                Map.entry("eligibleSegmentIds", List.of("s1", "s2")),
                Map.entry("segments", List.of(Map.of("segmentId", "s1", "outcome", "analyzed"),
                        Map.of("segmentId", "s2", "outcome", "partial"))),
                Map.entry("eligibleDependencyIds", List.of("checkout-catalog")),
                Map.entry("dependencies", List.of(Map.of("dependencyId", "checkout-catalog", "outcome", "confirmed"))),
                Map.entry("candidates", List.of(
                        Map.of("candidateId", "c1", "defectId", "G-1", "stage", "primary",
                                "outcome", "published", "verificationOutcome", "supported"),
                        Map.of("candidateId", "c2", "defectId", "G-2", "stage", "independent",
                                "outcome", "published-unverified", "verificationOutcome", "unresolved"),
                        Map.of("candidateId", "c3", "defectId", "FP-1", "stage", "primary",
                                "falsePositiveId", "false-1", "outcome", "refuted",
                                "verificationOutcome", "refuted"),
                        Map.of("candidateId", "c4", "defectId", "G-1", "stage", "primary",
                                "outcome", "published", "verificationOutcome", "supported"),
                        Map.of("candidateId", "c5", "defectId", "FP-2", "stage", "independent",
                                "falsePositiveId", "false-1", "outcome", "published",
                                "verificationOutcome", "supported"))),
                Map.entry("lifecycleComplete", true),
                Map.entry("accountedCandidateCount", 5),
                Map.entry("stageCompletion", Map.of("primaryDiscovery", "complete", "independentDiscovery", "complete",
                        "verification", "complete", "publication", "complete")),
                Map.entry("limitations", Map.of("generationTruncated", false, "contextLimited", false,
                        "retrievalLimited", false, "deadlineExhausted", false, "callBudgetExhausted", false)),
                Map.entry("resources", Map.of("modelCalls", 4, "estimatedInputTokens", 1500, "observedInputTokens", 1200,
                        "observedGeneratedTokens", 200, "modelLoads", 1, "modelSwitches", 1, "retrievals", 3,
                        "cacheHits", 1, "cacheMisses", 2)));

        var scored = GoldBenchmark.score(List.of(testCase), "smoke");
        assertEquals(0.5, scored.get("primaryDiscoveryRecall"));
        assertEquals(0.5, scored.get("independentMarginalRecall"));
        assertEquals(1.0, scored.get("publishedRecall"));
        assertEquals(2.0 / 3.0, scored.get("precision"));
        assertEquals(1, scored.get("publishedFalsePositives"));
        assertEquals(1.0, scored.get("verifierTrueCandidateRetention"));
        assertEquals(0.0, scored.get("falseCandidateSuppression"));
        assertEquals(1.0, scored.get("segmentCoverage"));
        assertEquals(0.5, scored.get("analyzedSegmentCoverage"));
        assertEquals(1.0, scored.get("semanticDependencyCoverage"));
        assertEquals(4L, ((Map<?, ?>) scored.get("resources")).get("modelCalls"));
    }

    @Test
    void reportsMissingSegmentsAndRejectsUnaccountedCandidates() {
        var invalid = Map.<String, Object>ofEntries(
                Map.entry("caseId", "bad"),
                Map.entry("partition", "smoke"),
                Map.entry("expectedDefectIds", List.of("G-1")),
                Map.entry("eligibleSegmentIds", List.of("s1")),
                Map.entry("segments", List.of()),
                Map.entry("eligibleDependencyIds", List.of()),
                Map.entry("dependencies", List.of()),
                Map.entry("candidates", List.of()),
                Map.entry("lifecycleComplete", true),
                Map.entry("accountedCandidateCount", 0),
                Map.entry("stageCompletion", Map.of("primaryDiscovery", "complete", "independentDiscovery", "disabled",
                        "verification", "disabled", "publication", "disabled")),
                Map.entry("limitations", Map.of("generationTruncated", false, "contextLimited", false,
                        "retrievalLimited", false, "deadlineExhausted", false, "callBudgetExhausted", false)),
                Map.entry("resources", Map.of("modelCalls", 0, "estimatedInputTokens", 0, "observedInputTokens", 0,
                        "observedGeneratedTokens", 0, "modelLoads", 0, "modelSwitches", 0,
                        "retrievals", 0, "cacheHits", 0, "cacheMisses", 0)));
        var scored = GoldBenchmark.score(List.of(invalid), "smoke");
        assertEquals(0.0, scored.get("segmentCoverage"));
        var inconsistent = new java.util.LinkedHashMap<String, Object>(invalid);
        inconsistent.put("lifecycleComplete", false);
        assertEquals(false, GoldBenchmark.score(List.of(inconsistent), "smoke")
                .get("candidateLifecycleComplete"));
        var clean = new java.util.LinkedHashMap<String, Object>(invalid);
        clean.put("expectedDefectIds", List.of());
        var cleanScore = GoldBenchmark.score(List.of(clean), "smoke");
        assertNull(cleanScore.get("primaryDiscoveryRecall"));
        assertNull(cleanScore.get("precision"));
        assertNull(cleanScore.get("falseCandidateSuppression"));
    }
}
