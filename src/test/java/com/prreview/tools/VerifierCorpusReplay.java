package com.prreview.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.prreview.agent.service.ReviewService;
import com.prreview.common.json.Json;
import com.prreview.domain.port.ReviewModel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class VerifierCorpusReplay {
    private static final String MODEL = "gpt-oss:20b";
    private static final List<String> PRIMARY_GENERATION_SETTINGS =
            List.of("MODEL_PROVIDER", "OLLAMA_MODEL", "OLLAMA_THINK", "REVIEW_OUTPUT_TOKENS");
    private static final List<Corpus> CORPORA = List.of(
            new Corpus("ui", "reports/phase3/captured-prs/ui", "verifier-corpus-ui.json",
                    List.of("verifier-ui-001", "verifier-ui-002", "verifier-ui-003",
                            "verifier-ui-004", "verifier-ui-005")),
            new Corpus("service", "reports/phase3/captured-prs/service", "verifier-corpus-service.json",
                    List.of("verifier-service-001", "verifier-service-002",
                            "verifier-service-003", "verifier-service-004")),
            new Corpus("array", "fixtures/phase2/single-array-boundary", "verifier-corpus-array.json",
                    List.of("verifier-array-001")));

    @Test
    void replayConfigurationUsesSnapshotAndClassifiesFrozenPrimarySettingsAsInactive() {
        var replay = replayConfig(11434);
        var production = Map.<String, Object>ofEntries(
                Map.entry("MODEL_PROVIDER", "ollama"),
                Map.entry("OLLAMA_MODEL", MODEL),
                Map.entry("OLLAMA_THINK", "low"),
                Map.entry("OLLAMA_CONTEXT_LENGTH", "32768"),
                Map.entry("OLLAMA_MAX_OUTPUT_TOKENS", "16384"),
                Map.entry("REVIEW_OUTPUT_TOKENS", "8192"),
                Map.entry("RECOVERY_OUTPUT_TOKENS", "12288"),
                Map.entry("VERIFIER_PROVIDER", "ollama"),
                Map.entry("VERIFIER_MODEL", MODEL),
                Map.entry("VERIFIER_THINK", "low"),
                Map.entry("VERIFIER_OUTPUT_TOKENS", "4096"),
                Map.entry("REVIEW_MODE", "verified"),
                Map.entry("REVIEW_EXECUTION_MODE", "phase-separated"),
                Map.entry("REVIEW_FILES_PER_BATCH", "1"),
                Map.entry("REVIEW_PUBLICATION_GATE", "recall"),
                Map.entry("REVIEW_INVESTIGATION", "false"),
                Map.entry("REVIEW_DISCOVERY_PASS", "context"),
                Map.entry("OLLAMA_TEMPERATURE", 0));
        var snapshot = Map.<String, Object>of(
                "snapshotId", "captured-fixture",
                "capturedAtUtc", "2026-12-03T19:31:42Z",
                "container", Map.of("name", "agent-worker", "imageId", "sha256:fixture"),
                "applicationExecutable", Map.of("sha256", "fixture"),
                "effectiveRelevantConfiguration", production);
        var comparison = productionConfigurationComparison(replay, snapshot);
        var differences =
                Json.list(comparison.get("activeParameterDifferences")).stream().map(Json::map).toList();
        var inactive =
                Json.list(comparison.get("inactiveParameterDifferences")).stream().map(Json::map).toList();

        assertEquals("8192", replay.get("REVIEW_OUTPUT_TOKENS"));
        assertEquals("4096", replay.get("VERIFIER_OUTPUT_TOKENS"));
        assertEquals("low", replay.get("OLLAMA_THINK"));
        assertEquals(2, differences.size());
        var discovery = differences.stream()
                .filter(item -> "REVIEW_DISCOVERY_PASS".equals(item.get("setting")))
                .findFirst().orElseThrow();
        assertEquals("context", discovery.get("productionValue"));
        assertEquals("false", discovery.get("harnessValue"));
        assertTrue(String.valueOf(discovery.get("reason")).contains("no saved discovery responses"));
        assertEquals(PRIMARY_GENERATION_SETTINGS.size(), inactive.size());
        assertTrue(inactive.stream().allMatch(item -> Boolean.FALSE.equals(item.get("activeForExperiment"))));
        assertTrue(inactive.stream().anyMatch(item ->
                "REVIEW_OUTPUT_TOKENS".equals(item.get("setting"))
                        && Boolean.FALSE.equals(item.get("different"))));
        assertEquals("captured-fixture", Json.map(comparison.get("productionSnapshot")).get("snapshotId"));
    }

    @Test
    void replaySavedVerifierResponsesWithPrivateEvidencePreserved() throws Exception {
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        Path privateEvidence = Path.of(requiredEnv("VERIFIER_REPLAY_DIR")).toAbsolutePath().normalize();
        Files.createDirectories(privateEvidence);
        Path inputRoot = privateEvidence.resolve("inputs");
        Path outputRoot = privateEvidence.resolve("outputs");
        Path exchangeRoot = privateEvidence.resolve("provider-exchanges");
        Files.createDirectories(inputRoot);
        Files.createDirectories(outputRoot);
        Files.createDirectories(exchangeRoot);

        Instant startedAt = Instant.parse(requiredEnv("VERIFIER_REPLAY_STARTED_AT_UTC"));
        String gitCommit = requiredEnv("VERIFIER_REPLAY_GIT_COMMIT");
        String diffSha256 = requiredEnv("VERIFIER_REPLAY_DIFF_SHA256");
        String mavenVersion = requiredEnv("VERIFIER_REPLAY_MAVEN_VERSION");
        Path productionConfigPath =
                Path.of(requiredEnv("VERIFIER_REPLAY_PRODUCTION_CONFIG")).toAbsolutePath().normalize();
        Map<String, Object> productionSnapshot = readObject(productionConfigPath);
        Map<String, Object> productionConfiguration =
                Json.map(productionSnapshot.get("effectiveRelevantConfiguration"));
        if (Json.text(productionSnapshot, "snapshotId").isBlank()
                || Json.text(productionSnapshot, "capturedAtUtc").isBlank()
                || Json.text(Json.map(productionSnapshot.get("container")), "imageId").isBlank()
                || Json.text(Json.map(productionSnapshot.get("applicationExecutable")), "sha256").isBlank())
            throw new IOException("Production configuration evidence is missing runtime identity fields");
        if (!productionConfiguration.containsKey("REVIEW_OUTPUT_TOKENS")
                || !productionConfiguration.containsKey("VERIFIER_OUTPUT_TOKENS")
                || !productionConfiguration.containsKey("OLLAMA_TEMPERATURE"))
            throw new IOException("Production configuration snapshot is missing required allowlisted settings");
        Path preservedProductionConfig = inputRoot.resolve("production-config.json");
        copyFile(productionConfigPath, preservedProductionConfig);
        String productionConfigSha256 = sha256(Files.readAllBytes(preservedProductionConfig));
        Map<String, Object> modelFingerprint = readObject(root.resolve(
                "reports/phase3/semantic-final/fingerprint.json"));
        Map<String, Object> modelIdentity = Json.map(modelFingerprint.get("models"));
        Map<String, Object> model = Json.map(modelIdentity.get(MODEL));
        String modelDigest = Json.text(model, "digest");
        List<Object> candidateIdentities = new ArrayList<>();
        List<Object> corpusRuns = new ArrayList<>();
        List<CallRecord> allCalls = new ArrayList<>();
        Set<String> usedResponses = new LinkedHashSet<>();

        copyFile(root.resolve("reports/phase3/semantic-final/verifier-measurements.json"),
                inputRoot.resolve("verifier-measurements.json"));
        copyFile(root.resolve("reports/phase3/semantic-final/fingerprint.json"),
                inputRoot.resolve("model-fingerprint.json"));
        copyFile(root.resolve("reports/phase3/semantic-final/model-gpt-oss-20b.json"),
                inputRoot.resolve("model-metadata.json"));

        for (Corpus corpus : CORPORA) {
            Path sourcePath = root.resolve(corpus.sourceDirectory());
            Path corpusReport = root.resolve("reports/phase3/semantic-final").resolve(corpus.reportName());
            Path corpusInputs = inputRoot.resolve(corpus.name());
            copyFile(corpusReport, corpusInputs.resolve(corpus.reportName()));
            copyTree(sourcePath, corpusInputs.resolve("source-snapshot"));

            var source = new ReviewReplay.FixtureChangeSource(sourcePath, null);
            ReviewReplay.validateFrozenSnapshot(List.of(corpusReport), source.snapshot());
            ReviewModel frozen = ReviewReplay.frozenFindings(List.of(corpusReport));
            List<Map<String, Object>> candidates = frozen.outstandingCandidates();
            assertEquals(corpus.expectedCandidateCount(), candidates.size(), corpus.name());
            for (Map<String, Object> candidate : candidates) {
                String id = Json.text(candidate, "candidateId");
                candidateIdentities.add(Map.of(
                        "corpus", corpus.name(),
                        "candidateId", id,
                        "file", candidate.get("file"),
                        "line", candidate.get("line")));
            }

            Map<String, SavedResponse> savedResponses = loadSavedResponses(root, corpus, candidates, corpusInputs);
            var state = new ProviderState(corpus, savedResponses, modelDigest,
                    exchangeRoot, inputRoot, root.resolve("reports/phase3/semantic-final/verifier-measurements.json"));
            var server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", state::handle);
            server.start();
            Map<String, String> effectiveConfig = replayConfig(server.getAddress().getPort());
            Map<String, Object> report;
            try (var service = new ReviewService(effectiveConfig, "github",
                    source.snapshot().repository(), frozen,
                    new com.prreview.common.concurrent.ConcurrencyGate(1, 8, Duration.ofMinutes(30)))) {
                report = service.review(source);
            } finally {
                server.stop(0);
            }
            if (!state.failures.isEmpty())
                throw new IOException("Frozen provider replay failed for " + corpus.name() + ": "
                        + String.join("; ", state.failures));

            Map<String, Object> run = new LinkedHashMap<>();
            run.put("corpus", corpus.name());
            run.put("candidateIds", candidates.stream().map(candidate -> candidate.get("candidateId")).toList());
            run.put("executionMode", effectiveConfig.get("REVIEW_EXECUTION_MODE"));
            run.put("publicationGate", effectiveConfig.get("REVIEW_PUBLICATION_GATE"));
            run.put("effectiveConfiguration", safeConfig(effectiveConfig));
            run.put("productionConfigurationComparison",
                    productionConfigurationComparison(effectiveConfig, productionSnapshot));
            run.put("model", MODEL);
            run.put("modelDigest", modelDigest);
            run.put("providerCalls", state.calls.size());
            run.put("report", report);
            writeJson(outputRoot.resolve(corpus.name() + "-review-report.json"), report);
            writeJson(outputRoot.resolve(corpus.name() + "-run-metadata.json"), run);
            corpusRuns.add(run);
            allCalls.addAll(state.calls);
            usedResponses.addAll(state.usedResponses);
        }

        assertEquals(10, usedResponses.size(), "Every saved raw verifier response must be replayed");
        assertEquals(11, candidateIdentities.size());
        var distinctIds = new LinkedHashSet<String>();
        for (Object value : candidateIdentities)
            assertTrue(distinctIds.add(Json.text(Json.map(value), "candidateId")));

        Map<String, String> adjudications = loadAdjudicationsAfterReplay(
                root.resolve("reports/phase3/semantic-final/verifier-corpus-private.json"));
        List<Object> results = summarizeCandidates(corpusRuns, adjudications);
        assertEquals(11, results.size());
        Map<String, Object> totals = summarize(results, allCalls, corpusRuns);
        assertEquals(5L, totals.get("genuineCandidates"));
        assertEquals(6L, totals.get("falseCandidates"));

        Map<String, Object> evidenceManifest = new LinkedHashMap<>();
        evidenceManifest.put("executionIdentifier", privateEvidence.getFileName().toString());
        evidenceManifest.put("gitCommit", gitCommit);
        evidenceManifest.put("gitDiffSha256", diffSha256);
        evidenceManifest.put("javaRuntime", System.getProperty("java.runtime.version"));
        evidenceManifest.put("mavenVersion", mavenVersion);
        evidenceManifest.put("startedAtUtc", startedAt.toString());
        evidenceManifest.put("endedAtUtc", Instant.now().toString());
        evidenceManifest.put("model", MODEL);
        evidenceManifest.put("modelDigest", modelDigest);
        evidenceManifest.put("productionConfigurationSnapshot", Map.of(
                "path", "inputs/production-config.json",
                "sha256", productionConfigSha256,
                "snapshotId", productionSnapshot.get("snapshotId"),
                "capturedAtUtc", productionSnapshot.get("capturedAtUtc"),
                "container", productionSnapshot.get("container"),
                "applicationExecutable", productionSnapshot.get("applicationExecutable")));
        evidenceManifest.put("savedResponseModel", MODEL);
        evidenceManifest.put("savedResponseModelDigest", modelDigest);
        evidenceManifest.put("requestModels", allCalls.stream().map(CallRecord::metadata)
                .map(metadata -> metadata.get("requestModel")).distinct().toList());
        evidenceManifest.put("executableFingerprints", executableFingerprints(root));
        evidenceManifest.put("promptAndSchemaVersions", promptAndSchemaVersions(allCalls));
        evidenceManifest.put("sourceSnapshots", sourceSnapshotHashes(inputRoot));
        evidenceManifest.put("candidateIdentities", candidateIdentities);
        evidenceManifest.put("savedResponseFilesUsed", usedResponses);
        evidenceManifest.put("providerCalls", allCalls.stream().map(CallRecord::metadata).toList());
        evidenceManifest.put("corpusRuns", corpusRuns.stream().map(value -> {
            Map<String, Object> run = Json.map(value);
            var copy = new LinkedHashMap<>(run);
            copy.remove("report");
            return copy;
        }).toList());
        writeJson(privateEvidence.resolve("execution-manifest.json"), evidenceManifest);
        writeJson(privateEvidence.resolve("candidate-results.json"), results);
        writeJson(privateEvidence.resolve("adjudication-results.json"), adjudications.entrySet().stream()
                .map(entry -> Map.of("candidateId", entry.getKey(), "adjudication", entry.getValue()))
                .toList());
        writeJson(privateEvidence.resolve("replay-summary.json"), totals);
        assertNotNull(totals.get("technicalCoverageFailures"));
        System.out.println("Frozen verifier replay: " + Json.write(totals));
    }

    private static Map<String, String> replayConfig(int port) {
        var config = new LinkedHashMap<String, String>();
        config.put("OLLAMA_BASE_URL", "http://127.0.0.1:" + port + "/");
        config.put("MODEL_PROVIDER", "ollama");
        config.put("OLLAMA_MODEL", MODEL);
        config.put("OLLAMA_CONTEXT_LENGTH", "32768");
        config.put("OLLAMA_MAX_OUTPUT_TOKENS", "16384");
        config.put("OLLAMA_THINK", "low");
        config.put("REVIEW_OUTPUT_TOKENS", "8192");
        config.put("RECOVERY_OUTPUT_TOKENS", "12288");
        config.put("VERIFIER_PROVIDER", "ollama");
        config.put("VERIFIER_MODEL", MODEL);
        config.put("VERIFIER_THINK", "low");
        config.put("VERIFIER_OUTPUT_TOKENS", "4096");
        config.put("REVIEW_MODE", "verified");
        config.put("REVIEW_EXECUTION_MODE", "phase-separated");
        config.put("REVIEW_FILES_PER_BATCH", "1");
        config.put("REVIEW_PUBLICATION_GATE", "recall");
        config.put("REVIEW_INVESTIGATION", "false");
        config.put("REVIEW_DISCOVERY_PASS", "false");
        return config;
    }

    private static Map<String, Object> productionConfigurationComparison(
            Map<String, String> replay, Map<String, Object> snapshot) {
        Map<String, Object> production =
                Json.map(snapshot.get("effectiveRelevantConfiguration"));
        var harness = new LinkedHashMap<String, Object>(safeConfig(replay));
        harness.put("OLLAMA_TEMPERATURE", 0);

        var activeDifferences = new ArrayList<Map<String, Object>>();
        for (var entry : production.entrySet()) {
            String setting = entry.getKey();
            if (PRIMARY_GENERATION_SETTINGS.contains(setting) || "OLLAMA_TEMPERATURE".equals(setting))
                continue;
            String harnessValue = replay.get(setting);
            if (!String.valueOf(entry.getValue()).equals(harnessValue)) {
                String reason = "Effective setting differs from the captured running-container snapshot.";
                if ("REVIEW_DISCOVERY_PASS".equals(setting))
                    reason = "This replay uses saved verifier responses only; it has no saved discovery responses.";
                activeDifferences.add(Map.of(
                        "setting", setting,
                        "productionValue", String.valueOf(entry.getValue()),
                        "harnessValue", String.valueOf(harnessValue),
                        "reason", reason));
            }
        }
        activeDifferences.add(Map.of(
                "setting", "OLLAMA_BASE_URL",
                "productionValue", "not captured (excluded from allowlist)",
                "harnessValue", "loopback fake provider; no inference",
                "reason", "Frozen verifier replay consumes saved responses and does not call production Ollama."));

        var inactiveDifferences = new ArrayList<Map<String, Object>>();
        for (String setting : PRIMARY_GENERATION_SETTINGS) {
            Object productionValue = production.getOrDefault(setting, "not configured");
            String harnessValue = replay.get(setting);
            inactiveDifferences.add(Map.of(
                    "setting", setting,
                    "productionValue", String.valueOf(productionValue),
                    "harnessValue", String.valueOf(harnessValue),
                    "different", !String.valueOf(productionValue).equals(harnessValue),
                    "activeForExperiment", false,
                    "reason", "Frozen-primary replay does not execute primary inference."));
        }
        return Map.of(
                "productionSnapshot", Map.of(
                        "snapshotId", snapshot.get("snapshotId"),
                        "capturedAtUtc", snapshot.get("capturedAtUtc"),
                        "container", snapshot.get("container"),
                        "applicationExecutable", snapshot.get("applicationExecutable")),
                "harnessConfiguration", harness,
                "activeParameterDifferences", activeDifferences,
                "inactiveParameterDifferences", inactiveDifferences,
                "equivalenceClaim", "Not asserted; values are compared against the captured container snapshot.");
    }

    private static Map<String, Object> safeConfig(Map<String, String> config) {
        var safe = new LinkedHashMap<String, Object>(config);
        safe.remove("OLLAMA_BASE_URL");
        safe.put("OLLAMA_BASE_URL", "loopback fake provider; no external inference");
        return safe;
    }

    private static Map<String, SavedResponse> loadSavedResponses(Path root, Corpus corpus,
            List<Map<String, Object>> candidates, Path evidenceDirectory) throws Exception {
        var idsByKey = new LinkedHashMap<String, String>();
        for (Map<String, Object> candidate : candidates)
            idsByKey.put(candidateKey(candidate), Json.text(candidate, "candidateId"));
        var responses = new LinkedHashMap<String, SavedResponse>();
        for (String prefix : corpus.responsePrefixes()) {
            Path requestPath = root.resolve("reports/phase3/semantic-final").resolve(prefix + ".request.json");
            Path responsePath = root.resolve("reports/phase3/semantic-final").resolve(prefix + ".response.json");
            byte[] requestBytes = Files.readAllBytes(requestPath);
            Map<String, Object> request = Json.object(new String(requestBytes, StandardCharsets.UTF_8));
            Map<String, Object> userMessage = Json.map(Json.list(request.get("messages")).stream()
                    .map(Json::map).filter(message -> "user".equals(message.get("role")))
                    .findFirst().orElseThrow(() -> new IOException("Missing saved user prompt: " + requestPath)));
            Map<String, Object> payload = Json.object(Json.text(userMessage, "content"));
            List<String> ids = new ArrayList<>();
            for (Object value : Json.list(payload.get("candidates"))) {
                Map<String, Object> candidate = Json.map(value);
                String id = idsByKey.get(candidateKey(candidate));
                if (id == null) throw new IOException("Saved request candidate does not match the frozen corpus: "
                        + candidate.get("file") + ":" + candidate.get("line"));
                ids.add(id);
            }
            var saved = new SavedResponse(prefix, requestPath, responsePath, ids,
                    sha256(requestBytes), sha256(Files.readAllBytes(responsePath)));
            String key = groupKey(ids);
            if (responses.putIfAbsent(key, saved) != null)
                throw new IOException("Duplicate saved verifier response group: " + prefix);
            copyFile(requestPath, evidenceDirectory.resolve(prefix + ".request.json"));
            copyFile(responsePath, evidenceDirectory.resolve(prefix + ".response.json"));
        }
        return responses;
    }

    private static Map<String, String> loadAdjudicationsAfterReplay(Path path) throws Exception {
        List<Object> entries = Json.list(Json.read(Files.readString(path),
                new io.modelcontextprotocol.json.TypeRef<>() {}));
        var adjudications = new LinkedHashMap<String, String>();
        for (Object value : entries) {
            Map<String, Object> entry = Json.map(value);
            if (!(entry.get("candidateId") instanceof String id)) continue;
            String label = Json.text(entry, "adjudication");
            if (!Set.of("true", "false").contains(label))
                throw new IOException("Invalid adjudication label for candidate " + id);
            if (adjudications.putIfAbsent(id, label) != null)
                throw new IOException("Duplicate adjudication for candidate " + id);
        }
        assertEquals(11, adjudications.size(), "Expected an adjudication for each frozen candidate");
        return adjudications;
    }

    private static List<Object> summarizeCandidates(List<Object> corpusRuns,
            Map<String, String> adjudications) throws IOException {
        var results = new ArrayList<Object>();
        var seen = new LinkedHashSet<String>();
        for (Object runValue : corpusRuns) {
            Map<String, Object> run = Json.map(runValue);
            String corpus = Json.text(run, "corpus");
            Map<String, Object> report = Json.map(run.get("report"));
            var lifecycle = new LinkedHashMap<String, Map<String, Object>>();
            for (Object value : Json.list(report.getOrDefault("candidateLifecycle", List.of()))) {
                Map<String, Object> entry = Json.map(value);
                lifecycle.put(Json.text(entry, "candidateId"), entry);
            }
            var decisions = new LinkedHashMap<String, Map<String, Object>>();
            Map<String, Object> verification = Json.map(report.get("verification"));
            for (Object batchValue : Json.list(verification.getOrDefault("batches", List.of()))) {
                Map<String, Object> batch = Json.map(batchValue);
                List<Object> ids = Json.list(batch.getOrDefault("candidateIds", List.of()));
                for (Object checkValue : Json.list(batch.getOrDefault("evidenceChecks", List.of()))) {
                    Map<String, Object> check = Json.map(checkValue);
                    int index = ((Number) check.get("index")).intValue();
                    if (index < 0 || index >= ids.size()) throw new IOException("Invalid verifier candidate index");
                    decisions.put(String.valueOf(ids.get(index)), check);
                }
            }
            for (Object candidateIdValue : Json.list(run.get("candidateIds"))) {
                String candidateId = String.valueOf(candidateIdValue);
                if (!seen.add(candidateId)) throw new IOException("Duplicate candidate in replay output: " + candidateId);
                Map<String, Object> check = decisions.getOrDefault(candidateId, Map.of());
                Map<String, Object> lifecycleEntry = lifecycle.getOrDefault(candidateId, Map.of());
                String semanticOutcome = String.valueOf(check.getOrDefault("semanticOutcome", "unavailable"));
                String disposition = String.valueOf(check.getOrDefault("disposition", "unresolved"));
                String status = String.valueOf(lifecycleEntry.getOrDefault("status", "unavailable"));
                results.add(Map.of(
                        "corpus", corpus,
                        "candidateId", candidateId,
                        "adjudication", requiredAdjudication(adjudications, candidateId),
                        "semanticOutcome", semanticOutcome,
                        "disposition", disposition,
                        "status", status,
                        "outcome", String.valueOf(check.getOrDefault("outcome", status))));
            }
        }
        return results;
    }

    private static String requiredAdjudication(Map<String, String> adjudications, String id) throws IOException {
        String label = adjudications.get(id);
        if (label == null) throw new IOException("Missing adjudication for candidate " + id);
        return label;
    }

    private static Map<String, Object> summarize(List<Object> results, List<CallRecord> calls,
            List<Object> corpusRuns) {
        long genuine = results.stream().map(Json::map).filter(row -> "true".equals(row.get("adjudication"))).count();
        long falseCandidates = results.size() - genuine;
        long genuineRetained = count(results, "true", "publish");
        long genuineSuppressed = count(results, "true", "suppress");
        long falseRetained = count(results, "false", "publish");
        long falseSuppressed = count(results, "false", "suppress");
        var outcomes = new LinkedHashMap<String, Long>();
        for (String outcome : List.of("supported", "refuted", "unresolved", "unavailable"))
            outcomes.put(outcome, results.stream().map(Json::map)
                    .filter(row -> outcome.equals(row.get("semanticOutcome"))).count());
        long retainedUnverified = results.stream().map(Json::map)
                .filter(row -> "publish".equals(row.get("disposition"))
                        && !"supported".equals(row.get("semanticOutcome"))).count();
        long technicalFailures = 0;
        long providerFailures = calls.stream().map(CallRecord::metadata)
                .filter(metadata -> Boolean.TRUE.equals(metadata.get("providerFailure"))).count();
        for (Object runValue : corpusRuns) {
            Map<String, Object> report = Json.map(Json.map(runValue).get("report"));
            Map<String, Object> verification = Json.map(report.get("verification"));
            for (Object batchValue : Json.list(verification.getOrDefault("batches", List.of()))) {
                Object failures = Json.map(batchValue).get("contextFailures");
                if (failures instanceof Number count) technicalFailures += count.longValue();
            }
        }
        return Map.ofEntries(
                Map.entry("candidateCount", results.size()),
                Map.entry("genuineCandidates", genuine),
                Map.entry("falseCandidates", falseCandidates),
                Map.entry("genuineRetained", genuineRetained),
                Map.entry("genuineSuppressed", genuineSuppressed),
                Map.entry("falseRetained", falseRetained),
                Map.entry("falseSuppressed", falseSuppressed),
                Map.entry("semanticOutcomes", outcomes),
                Map.entry("retainedUnverified", retainedUnverified),
                Map.entry("technicalCoverageFailures", technicalFailures),
                Map.entry("providerFailures", providerFailures),
                Map.entry("providerCalls", calls.size()),
                Map.entry("productionIndependentCounterevidenceAdjudicatorConfigured", false),
                Map.entry("productionAdjudicatorNote",
                        "Production has no configured independent factual-counterevidence adjudicator."),
                Map.entry("interpretation",
                        "Recall retention, including retaining all candidates, is not evidence of semantic improvement."));
    }

    private static long count(List<Object> results, String label, String disposition) {
        return results.stream().map(Json::map)
                .filter(row -> label.equals(row.get("adjudication")) && disposition.equals(row.get("disposition")))
                .count();
    }

    private static Map<String, Object> executableFingerprints(Path root) throws Exception {
        var result = new LinkedHashMap<String, Object>();
        for (String path : List.of(
                "src/main/java/com/prreview/agent/service/CandidateVerifier.java",
                "src/main/java/com/prreview/agent/service/ReviewService.java",
                "src/main/java/com/prreview/tools/ReviewReplay.java",
                "src/test/java/com/prreview/tools/VerifierCorpusReplay.java",
                "pom.xml")) {
            result.put(path, sha256(Files.readAllBytes(root.resolve(path))));
        }
        for (String path : List.of(
                "target/classes/com/prreview/agent/service/CandidateVerifier.class",
                "target/classes/com/prreview/agent/service/ReviewService.class",
                "target/classes/com/prreview/tools/ReviewReplay.class",
                "target/test-classes/com/prreview/tools/VerifierCorpusReplay.class")) {
            result.put(path, sha256(Files.readAllBytes(root.resolve(path))));
        }
        return result;
    }

    private static List<Object> promptAndSchemaVersions(List<CallRecord> calls) {
        var versions = new LinkedHashMap<String, Object>();
        for (CallRecord call : calls) {
            versions.put(call.promptSha256(), Map.of(
                    "promptSha256", call.promptSha256(),
                    "schemaSha256", call.schemaSha256()));
        }
        return new ArrayList<>(versions.values());
    }

    private static Map<String, String> sourceSnapshotHashes(Path inputRoot) throws Exception {
        var hashes = new LinkedHashMap<String, String>();
        for (Corpus corpus : CORPORA) {
            Path snapshot = inputRoot.resolve(corpus.name()).resolve("source-snapshot");
            try (var files = Files.walk(snapshot)) {
                for (Path file : files.filter(Files::isRegularFile).sorted().toList())
                    hashes.put(inputRoot.relativize(file).toString(), sha256(Files.readAllBytes(file)));
            }
        }
        return hashes;
    }

    private static Map<String, Object> readObject(Path path) throws Exception {
        return Json.object(Files.readString(path));
    }

    private static void writeJson(Path path, Object value) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, Json.write(value), StandardCharsets.UTF_8);
    }

    private static void copyFile(Path source, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        Files.copy(source, target);
    }

    private static void copyTree(Path source, Path target) throws IOException {
        try (var paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) Files.createDirectories(destination);
                else copyFile(path, destination);
            }
        }
    }

    private static String candidateKey(Map<String, Object> candidate) {
        return String.valueOf(candidate.get("file")) + "\n"
                + String.valueOf(candidate.get("line")) + "\n"
                + String.valueOf(candidate.get("claim"));
    }

    private static String groupKey(List<String> candidateIds) {
        return String.join("\n", candidateIds);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String requiredEnv(String name) throws IOException {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IOException("Required replay variable is missing: " + name);
        return value;
    }

    private record Corpus(String name, String sourceDirectory, String reportName,
            List<String> responsePrefixes) {
        int expectedCandidateCount() {
            return switch (name) {
                case "ui", "service" -> 5;
                case "array" -> 1;
                default -> throw new IllegalStateException("Unknown frozen corpus: " + name);
            };
        }
    }

    private record SavedResponse(String prefix, Path requestPath, Path responsePath, List<String> candidateIds,
            String originalRequestSha256, String originalResponseSha256) {}

    private record CallRecord(String promptSha256, String schemaSha256, Map<String, Object> metadata) {}

    private static final class ProviderState {
        private final Corpus corpus;
        private final Map<String, SavedResponse> savedResponses;
        private final String modelDigest;
        private final Path exchangeRoot;
        private final Path inputRoot;
        private final Path measurementPath;
        private final AtomicInteger callNumber = new AtomicInteger();
        private final List<CallRecord> calls = new CopyOnWriteArrayList<>();
        private final Set<String> usedResponses = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private final List<String> failures = new CopyOnWriteArrayList<>();

        private ProviderState(Corpus corpus, Map<String, SavedResponse> savedResponses, String modelDigest,
                Path exchangeRoot, Path inputRoot, Path measurementPath) {
            this.corpus = corpus;
            this.savedResponses = savedResponses;
            this.modelDigest = modelDigest;
            this.exchangeRoot = exchangeRoot;
            this.inputRoot = inputRoot;
            this.measurementPath = measurementPath;
        }

        private void handle(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
            try {
                String path = exchange.getRequestURI().getPath();
                if ("/api/version".equals(path)) {
                    send(exchange, 200, Json.write(Map.of("version", "frozen-response-replay")));
                } else if ("/api/tags".equals(path)) {
                    send(exchange, 200, Json.write(Map.of("models", List.of(
                            Map.of("name", MODEL, "digest", modelDigest)))));
                } else if ("/api/show".equals(path)) {
                    send(exchange, 200, Json.write(Map.of(
                            "details", Map.of("family", "gpt-oss", "parameter_size", "20B"),
                            "capabilities", List.of("completion", "tools", "thinking"),
                            "thinking", Map.of("values", List.of("low", "medium", "high"), "default", "medium"))));
                } else if ("/api/chat".equals(path)) {
                    replayChat(exchange);
                } else {
                    throw new IOException("Unexpected fake-provider endpoint: " + path);
                }
            } catch (Exception failure) {
                failures.add(failure.toString());
                byte[] body = failure.toString().getBytes(StandardCharsets.UTF_8);
                if (exchange.getResponseCode() == -1) send(exchange, 500, body);
                else exchange.close();
            }
        }

        private void replayChat(com.sun.net.httpserver.HttpExchange exchange) throws Exception {
            long replayStartedAt = System.nanoTime();
            byte[] requestBytes = exchange.getRequestBody().readAllBytes();
            Map<String, Object> request = Json.object(new String(requestBytes, StandardCharsets.UTF_8));
            Map<String, Object> userMessage = Json.map(Json.list(request.get("messages")).stream()
                    .map(Json::map).filter(message -> "user".equals(message.get("role")))
                    .findFirst().orElseThrow(() -> new IOException("Missing current verifier user prompt")));
            Map<String, Object> payload = Json.object(Json.text(userMessage, "content"));
            var currentIds = new ArrayList<String>();
            for (Object value : Json.list(payload.get("candidates"))) {
                String id = candidateId(candidateKey(Json.map(value)));
                if (id == null) throw new IOException("Current verifier prompt contains an unknown candidate");
                currentIds.add(id);
            }
            SavedResponse saved = savedResponses.get(groupKey(currentIds));
            if (saved == null)
                throw new IOException("No saved raw response for current candidate group in " + corpus.name()
                        + ": " + currentIds);
            byte[] responseBytes = Files.readAllBytes(saved.responsePath());
            String callId = corpus.name() + "-" + String.format("%04d", callNumber.incrementAndGet());
            Path callDirectory = exchangeRoot.resolve(corpus.name());
            Files.createDirectories(callDirectory);
            Path currentRequestPath = callDirectory.resolve(callId + ".request.json");
            Path rawResponsePath = callDirectory.resolve(callId + ".response.json");
            Files.write(currentRequestPath, requestBytes);
            Files.write(rawResponsePath, responseBytes);
            Map<String, Object> savedResponse = Json.object(new String(responseBytes, StandardCharsets.UTF_8));
            String prompt = Json.text(Json.map(Json.list(request.get("messages")).getFirst()), "content");
            String schema = Json.write(request.get("format"));
            String promptSha = sha256(prompt.getBytes(StandardCharsets.UTF_8));
            String schemaSha = sha256(schema.getBytes(StandardCharsets.UTF_8));
            writeIfAbsent(inputRoot.resolve("prompts").resolve(promptSha + ".txt"),
                    prompt.getBytes(StandardCharsets.UTF_8));
            writeIfAbsent(inputRoot.resolve("schemas").resolve(schemaSha + ".json"),
                    schema.getBytes(StandardCharsets.UTF_8));
            Map<String, Object> metrics = findMeasurement(measurementPath, saved.prefix());
            String responseSha = sha256(responseBytes);
            var metadata = new LinkedHashMap<String, Object>();
            metadata.put("executionIdentifier", exchangeRoot.getParent().getFileName().toString());
            metadata.put("corpus", corpus.name());
            metadata.put("callId", callId);
            metadata.put("candidateIds", currentIds);
            metadata.put("requestModel", request.get("model"));
            metadata.put("requestModelDigest", MODEL.equals(request.get("model")) ? modelDigest : null);
            metadata.put("savedResponseModel", savedResponse.get("model"));
            metadata.put("savedResponseModelDigest", modelDigest);
            metadata.put("promptSha256", promptSha);
            metadata.put("schemaSha256", schemaSha);
            metadata.put("requestSha256", sha256(requestBytes));
            metadata.put("responseSha256", responseSha);
            metadata.put("savedRequest", saved.requestPath().getFileName().toString());
            metadata.put("savedRequestSha256", saved.originalRequestSha256());
            metadata.put("savedResponse", saved.responsePath().getFileName().toString());
            metadata.put("savedResponseSha256", saved.originalResponseSha256());
            metadata.put("inputTokens", metrics.get("inputTokens"));
            metadata.put("outputTokens", metrics.get("outputTokens"));
            metadata.put("terminationReason", savedResponse.get("done_reason"));
            metadata.put("generationDurationNs", savedResponse.get("total_duration"));
            metadata.put("replayExecutionDurationMs", (System.nanoTime() - replayStartedAt) / 1_000_000.0);
            metadata.put("executionKind", "saved-response replay; no model generation");
            metadata.put("providerFailure", false);
            writeJson(callDirectory.resolve(callId + ".metadata.json"), metadata);
            calls.add(new CallRecord(promptSha, schemaSha, metadata));
            usedResponses.add(saved.responsePath().getFileName().toString());
            send(exchange, 200, responseBytes);
        }

        private String candidateId(String key) {
            for (SavedResponse saved : savedResponses.values()) {
                try {
                    Map<String, Object> request = Json.object(Files.readString(saved.requestPath()));
                    Map<String, Object> user = Json.map(Json.list(request.get("messages")).stream()
                            .map(Json::map).filter(message -> "user".equals(message.get("role")))
                            .findFirst().orElseThrow());
                    Map<String, Object> payload = Json.object(Json.text(user, "content"));
                    for (Object value : Json.list(payload.get("candidates")))
                        if (candidateKey(Json.map(value)).equals(key)) {
                            int index = Json.list(payload.get("candidates")).indexOf(value);
                            return saved.candidateIds().get(index);
                        }
                } catch (Exception failure) {
                    failures.add("Could not map candidate identity: " + failure);
                    return null;
                }
            }
            return null;
        }

        private static Map<String, Object> findMeasurement(Path measurementPath, String prefix) throws Exception {
            List<Object> measurements = Json.list(Json.read(Files.readString(measurementPath),
                    new io.modelcontextprotocol.json.TypeRef<>() {}));
            String expectedRequest = prefix + ".request.json";
            return measurements.stream().map(Json::map)
                    .filter(item -> expectedRequest.equals(item.get("request")))
                    .findFirst().orElseThrow(() -> new IOException("Missing saved token metrics for " + prefix));
        }

        private static void writeIfAbsent(Path path, byte[] bytes) throws IOException {
            Files.createDirectories(path.getParent());
            if (!Files.exists(path)) Files.write(path, bytes);
        }

        private static void send(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
                throws IOException {
            send(exchange, status, body.getBytes(StandardCharsets.UTF_8));
        }

        private static void send(com.sun.net.httpserver.HttpExchange exchange, int status, byte[] body)
                throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        }
    }
}
