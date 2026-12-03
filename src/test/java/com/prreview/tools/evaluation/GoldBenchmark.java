package com.prreview.tools.evaluation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Scores a human-adjudicated offline report by stable defect identity.
 *
 * <p>Model wording and coordinates are evidence for adjudication, not the gold identity itself.
 */
public final class GoldBenchmark {
    private GoldBenchmark() {}

    public static Map<String, Object> score(List<?> cases, String partition) {
        var selected = cases.stream().map(GoldBenchmark::map).filter(row ->
                partition.equals(row.get("partition"))).toList();
        if (selected.isEmpty()) throw new IllegalArgumentException("Benchmark partition is empty");

        int goldCount = 0;
        var primary = new LinkedHashSet<String>();
        var published = new LinkedHashSet<String>();
        var independent = new LinkedHashSet<String>();
        var publishedFalse = new LinkedHashSet<String>();
        var trueCandidates = new LinkedHashSet<String>();
        var retainedTrueCandidates = new LinkedHashSet<String>();
        var falseCandidates = new LinkedHashSet<String>();
        var suppressedFalseCandidates = new LinkedHashSet<String>();
        int segmentEligible = 0;
        int segmentAccounted = 0;
        int analyzedSegments = 0;
        var segmentOutcomes = new LinkedHashMap<String, Integer>();
        for (String outcome : List.of("analyzed", "excluded", "pending", "partial"))
            segmentOutcomes.put(outcome, 0);
        int originalCandidates = 0;
        int accountedCandidates = 0;
        boolean lifecycleComplete = true;
        var resources = new LinkedHashMap<String, Long>();
        for (String key : List.of("modelCalls", "estimatedInputTokens", "observedInputTokens",
                "observedGeneratedTokens", "modelLoads", "modelSwitches", "retrievals",
                "cacheHits", "cacheMisses")) resources.put(key, 0L);
        var stageCompletion = new LinkedHashMap<String, Map<String, Integer>>();
        for (String stage : List.of("primaryDiscovery", "independentDiscovery", "verification", "publication"))
            stageCompletion.put(stage, new LinkedHashMap<>());
        var stageOutcomes = Map.of(
                "primaryDiscovery", Set.of("complete", "partial", "failed"),
                "independentDiscovery", Set.of("complete", "partial", "failed", "disabled", "skipped"),
                "verification", Set.of("complete", "partial", "failed", "disabled", "skipped"),
                "publication", Set.of("complete", "partial", "failed", "disabled"));
        var limitations = new LinkedHashMap<String, Integer>();
        for (String key : List.of("generationTruncated", "contextLimited", "retrievalLimited",
                "deadlineExhausted", "callBudgetExhausted")) limitations.put(key, 0);
        int dependenciesEligible = 0;
        int dependenciesAccounted = 0;
        int dependenciesConfirmed = 0;

        for (var testCase : selected) {
            String caseId = text(testCase, "caseId");
            var expected = strings(testCase.get("expectedDefectIds"));
            if (new LinkedHashSet<>(expected).size() != expected.size())
                throw new IllegalArgumentException("Duplicate gold defect identity in " + caseId);
            var eligibleSegmentIds = new LinkedHashSet<>(strings(testCase.get("eligibleSegmentIds")));
            if (eligibleSegmentIds.size() != strings(testCase.get("eligibleSegmentIds")).size())
                throw new IllegalArgumentException("Duplicate eligible segment identity in " + caseId);
            var primaryIds = new LinkedHashSet<String>();
            var independentIds = new LinkedHashSet<String>();
            goldCount += expected.size();
            segmentEligible += eligibleSegmentIds.size();
            var accountedSegmentIds = new LinkedHashSet<String>();
            for (Object value : list(testCase.get("segments"))) {
                var segment = map(value);
                String segmentId = text(segment, "segmentId");
                String outcome = text(segment, "outcome");
                if (!segmentOutcomes.containsKey(outcome))
                    throw new IllegalArgumentException("Segment lacks an explicit coverage outcome in " + caseId);
                if (!eligibleSegmentIds.contains(segmentId) || !accountedSegmentIds.add(segmentId))
                    throw new IllegalArgumentException("Unexpected or duplicate segment in " + caseId);
                segmentOutcomes.put(outcome, segmentOutcomes.get(outcome) + 1);
                if (outcome.equals("analyzed")) analyzedSegments++;
            }
            segmentAccounted += accountedSegmentIds.size();

            var eligibleDependencies = new LinkedHashSet<>(strings(testCase.get("eligibleDependencyIds")));
            if (eligibleDependencies.size() != strings(testCase.get("eligibleDependencyIds")).size())
                throw new IllegalArgumentException("Duplicate dependency identity in " + caseId);
            dependenciesEligible += eligibleDependencies.size();
            var accountedDependencies = new LinkedHashSet<String>();
            for (Object value : list(testCase.get("dependencies"))) {
                var dependency = map(value);
                String dependencyId = text(dependency, "dependencyId");
                String outcome = text(dependency, "outcome");
                if (!Set.of("confirmed", "heuristic", "unresolved", "not-retrieved", "excluded").contains(outcome))
                    throw new IllegalArgumentException("Invalid dependency outcome in " + caseId);
                if (!eligibleDependencies.contains(dependencyId) || !accountedDependencies.add(dependencyId))
                    throw new IllegalArgumentException("Unexpected or duplicate dependency in " + caseId);
                if (outcome.equals("confirmed")) dependenciesConfirmed++;
            }
            dependenciesAccounted += accountedDependencies.size();

            var completions = map(testCase.get("stageCompletion"));
            for (String stage : stageCompletion.keySet()) {
                String outcome = text(completions, stage);
                if (!stageOutcomes.get(stage).contains(outcome))
                    throw new IllegalArgumentException("Invalid stage completion in " + caseId);
                Map<String, Integer> counts = stageCompletion.get(stage);
                counts.put(outcome, counts.getOrDefault(outcome, 0) + 1);
            }
            var caseLimitations = map(testCase.get("limitations"));
            for (String limitation : limitations.keySet()) {
                if (!(caseLimitations.get(limitation) instanceof Boolean occurred))
                    throw new IllegalArgumentException("Missing limitation state: " + limitation);
                if (occurred) limitations.put(limitation, limitations.get(limitation) + 1);
            }

            var candidates = list(testCase.get("candidates"));
            originalCandidates += candidates.size();
            var candidateIds = new LinkedHashSet<String>();
            for (Object value : candidates) {
                var candidate = map(value);
                String candidateId = text(candidate, "candidateId");
                if (!candidateIds.add(candidateId))
                    throw new IllegalArgumentException("Duplicate candidate identity in " + caseId);
                String stage = text(candidate, "stage");
                String outcome = text(candidate, "outcome");
                if (!Set.of("primary", "independent").contains(stage))
                    throw new IllegalArgumentException("Unknown discovery stage in " + caseId);
                if (!Set.of("published", "published-unverified", "published-unanchored", "refuted",
                        "withheld-unproven", "duplicate", "unresolved-repair", "verification-failed",
                        "recovery-failed", "invalid-response", "unresolved", "failed", "not-verified")
                        .contains(outcome))
                    throw new IllegalArgumentException("Unknown candidate outcome in " + caseId);
                String defectId = candidate.get("defectId") instanceof String id ? id : null;
                boolean knownTrue = defectId != null && expected.contains(defectId);
                if (knownTrue) {
                    if (stage.equals("primary")) primaryIds.add(defectId);
                    if (stage.equals("independent")) independentIds.add(defectId);
                    if (candidate.containsKey("verificationOutcome")) {
                        trueCandidates.add(defectId);
                        if (Set.of("supported", "published", "published-unverified",
                                "published-unanchored").contains(outcome))
                            retainedTrueCandidates.add(defectId);
                    }
                } else if (candidate.containsKey("verificationOutcome")) {
                    String falseId = candidate.get("falsePositiveId") instanceof String id
                            ? caseId + ":" + id : caseId + ":" + candidateId;
                    falseCandidates.add(falseId);
                    if (Set.of("refuted", "withheld-unproven").contains(outcome))
                        suppressedFalseCandidates.add(falseId);
                }
                if (Set.of("published", "published-unverified", "published-unanchored").contains(outcome)) {
                    if (knownTrue) {
                        published.add(defectId);
                    } else {
                        String falseId = candidate.get("falsePositiveId") instanceof String id
                                ? caseId + ":" + id : caseId + ":" + candidateId;
                        publishedFalse.add(falseId);
                    }
                }
            }
            int accounted = integer(testCase, "accountedCandidateCount");
            accountedCandidates += accounted;
            lifecycleComplete &= Boolean.TRUE.equals(testCase.get("lifecycleComplete"))
                    && accounted == candidates.size();
            primary.addAll(primaryIds);
            independentIds.removeAll(primaryIds);
            independent.addAll(independentIds);
            for (String key : resources.keySet()) {
                resources.put(key, resources.get(key) + integer(map(testCase.get("resources")), key));
            }
        }
        suppressedFalseCandidates.removeAll(publishedFalse);

        var result = new LinkedHashMap<String, Object>();
        result.put("partition", partition);
        result.put("cases", selected.size());
        result.put("eligibleDefects", goldCount);
        result.put("primaryDiscoveryRecall", ratio(primary.size(), goldCount));
        result.put("independentMarginalRecall", ratio(independent.size(), goldCount));
        result.put("publishedRecall", ratio(published.size(), goldCount));
        result.put("precision", ratio(published.size(), published.size() + publishedFalse.size()));
        result.put("publishedFalsePositives", publishedFalse.size());
        result.put("falseNegatives", goldCount - published.size());
        result.put("verifierTrueCandidateRetention",
                ratio(retainedTrueCandidates.size(), trueCandidates.size()));
        result.put("falseCandidateSuppression",
                ratio(suppressedFalseCandidates.size(), falseCandidates.size()));
        result.put("eligibleSegments", segmentEligible);
        result.put("accountedSegments", segmentAccounted);
        result.put("segmentCoverage", ratio(segmentAccounted, segmentEligible));
        result.put("segmentsExplicitlyAccounted", segmentEligible == segmentAccounted);
        result.put("analyzedSegments", analyzedSegments);
        result.put("analyzedSegmentCoverage", ratio(analyzedSegments, segmentEligible));
        result.put("segmentOutcomes", segmentOutcomes);
        result.put("eligibleDependencies", dependenciesEligible);
        result.put("accountedDependencies", dependenciesAccounted);
        result.put("semanticDependencyCoverage", ratio(dependenciesAccounted, dependenciesEligible));
        result.put("confirmedDependencyCoverage", ratio(dependenciesConfirmed, dependenciesEligible));
        result.put("stageCompletion", stageCompletion);
        result.put("limitations", limitations);
        result.put("originalCandidates", originalCandidates);
        result.put("accountedCandidates", accountedCandidates);
        result.put("candidateLifecycleComplete", lifecycleComplete);
        result.put("resources", resources);
        return result;
    }

    private static Double ratio(long numerator, long denominator) {
        return denominator == 0 ? null : (double) numerator / denominator;
    }

    private static int integer(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (!(value instanceof Number number)
                || number.longValue() < 0
                || number.doubleValue() != number.longValue()
                || number.longValue() > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Expected non-negative integer: " + key);
        return number.intValue();
    }

    private static String text(Map<String, Object> row, String key) {
        if (!(row.get(key) instanceof String value) || value.isBlank())
            throw new IllegalArgumentException("Expected non-empty string: " + key);
        return value;
    }

    private static List<String> strings(Object value) {
        var result = new ArrayList<String>();
        for (Object item : list(value)) {
            if (!(item instanceof String text) || text.isBlank())
                throw new IllegalArgumentException("Expected non-empty string list");
            result.add(text);
        }
        return result;
    }

    private static List<?> list(Object value) {
        if (!(value instanceof List<?> values)) throw new IllegalArgumentException("Expected array");
        return values;
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> values)) throw new IllegalArgumentException("Expected object");
        var result = new LinkedHashMap<String, Object>();
        values.forEach((key, item) -> {
            if (!(key instanceof String text)) throw new IllegalArgumentException("Expected string object key");
            result.put(text, item);
        });
        return result;
    }
}
