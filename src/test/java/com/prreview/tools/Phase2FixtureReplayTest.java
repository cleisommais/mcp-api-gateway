package com.prreview.tools;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class Phase2FixtureReplayTest {
    @Test
    void capturedPrCannotLoseBothIntegrityReferences(@org.junit.jupiter.api.io.TempDir Path dir)
            throws Exception {
        Path original = Path.of("fixtures", "phase2", "deleted-authorization-check");
        Path capture = dir.resolve("captured-prs").resolve("fixture");
        try (var files = java.nio.file.Files.walk(original)) {
            for (Path file : files.toList()) {
                Path target = capture.resolve(original.relativize(file).toString());
                if (java.nio.file.Files.isDirectory(file)) java.nio.file.Files.createDirectories(target);
                else java.nio.file.Files.copy(file, target);
            }
        }
        assertThrows(java.io.IOException.class, () -> new ReviewReplay.FixtureChangeSource(capture, null));
    }

    @Test
    void completeServiceAccountsForAssignedDuplicateInvalidAndUnmatchedCandidates(
            @org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var source = new ReviewReplay.FixtureChangeSource(
                Path.of("fixtures", "phase2", "deleted-authorization-check"), null);
        var candidate = new LinkedHashMap<String, Object>(Map.of(
                "file", "src/demo/AdminPolicy.java", "line", 2, "severity", "HIGH",
                "claim", "Removing the authorization check allows access.",
                "explanation", "Authorization is removed.", "evidence", "@RequiresRole(\"ADMIN\")",
                "evidenceSide", "base", "claimType", "other", "claimNature", "runtime"));
        var findings = new ArrayList<Map<String, Object>>();
        for (String id : List.of("assigned", "duplicate", "invalid", "unmatched")) {
            var item = new LinkedHashMap<>(candidate);
            item.put("candidateId", id);
            if (id.equals("invalid")) item.put("evidence", "incorrect");
            if (id.equals("unmatched")) item.put("file", "missing.java");
            findings.add(item);
        }
        Path report = dir.resolve("frozen.json");
        java.nio.file.Files.writeString(report, com.prreview.common.json.Json.write(
                Map.of("model", "fixture", "findings", findings)));
        var server = fixtureProvider();
        server.start();
        try {
            for (String schedule : List.of("phase-separated", "per-batch")) {
                var model = ReviewReplay.frozenFindings(List.of(report));
                try (var service = new com.prreview.agent.service.ReviewService(Map.of(
                        "OLLAMA_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                        "REVIEW_MODE", "verified", "REVIEW_INVESTIGATION", "false",
                        "REVIEW_EXECUTION_MODE", schedule), "github", source.snapshot().repository(), model)) {
                    var lifecycle = com.prreview.common.json.Json.list(service.review(source).get("candidateLifecycle"));
                    assertEquals(4, lifecycle.size(), schedule);
                    var outcomes = new LinkedHashMap<String, Object>();
                    for (Object value : lifecycle) {
                        var entry = com.prreview.common.json.Json.map(value);
                        assertNull(outcomes.put((String) entry.get("candidateId"), entry.get("status")));
                    }
                    assertEquals("duplicate", outcomes.get("duplicate"));
                    assertEquals("invalid-primary-evidence", outcomes.get("invalid"));
                    assertEquals("unmatched-context", outcomes.get("unmatched"));
                    assertEquals("withheld-unproven", outcomes.get("assigned"));
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.api.TestFactory
    java.util.stream.Stream<org.junit.jupiter.api.DynamicTest> realHistoricalCorpusThroughService() {
        String path = System.getProperty("phase3.corpus");
        if (path == null) return java.util.stream.Stream.empty();
        return java.util.stream.Stream.of(org.junit.jupiter.api.DynamicTest.dynamicTest(
                "real Stage B corpus", () -> {
                    Path root = Path.of(path);
                    var server = fixtureProvider();
                    server.start();
                    int total = 0, claims = 0, classificationsMissing = 0, unmatched = 0, evidenceMismatch = 0;
                    var allIds = new java.util.HashSet<String>();
                    try {
                        for (String repository : List.of("gateway", "service", "ui")) {
                            var reports = List.of("coder-false", "gptoss-low", "qwen35-false").stream()
                                    .map(arm -> root.resolve("stageB").resolve(arm).resolve(repository + ".json")).toList();
                            var source = new ReviewReplay.FixtureChangeSource(
                                    root.resolve("captured-prs").resolve(repository), null);
                            ReviewReplay.validateFrozenSnapshot(reports, source.snapshot());
                            var model = ReviewReplay.frozenFindings(reports);
                            var originals = model.outstandingCandidates();
                            total += originals.size();
                            for (var candidate : originals) {
                                assertTrue(allIds.add((String) candidate.get("candidateId")));
                                if (candidate.get("claim") instanceof String text && !text.isBlank()) claims++;
                                if (!candidate.containsKey("claimType") || !candidate.containsKey("claimNature"))
                                    classificationsMissing++;
                            }
                            try (var service = new com.prreview.agent.service.ReviewService(Map.of(
                                    "OLLAMA_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                                    "REVIEW_MODE", "verified", "REVIEW_INVESTIGATION", "false",
                                    "REVIEW_FILES_PER_BATCH", "4"), "github", source.snapshot().repository(), model)) {
                                var result = service.review(source);
                                var batches = com.prreview.common.json.Json.list(
                                        com.prreview.common.json.Json.map(result.get("verification")).get("batches"));
                                var delivered = new java.util.HashSet<Object>();
                                for (Object batch : batches)
                                    for (Object id : com.prreview.common.json.Json.list(
                                            com.prreview.common.json.Json.map(batch).getOrDefault("candidateIds", List.of())))
                                        assertTrue(delivered.add(id), "Candidate delivered to more than one batch: " + id);
                                var lifecycle = com.prreview.common.json.Json.list(result.get("candidateLifecycle"));
                                assertEquals(originals.size(), lifecycle.size(), repository);
                                var expected = originals.stream().map(item -> item.get("candidateId"))
                                        .collect(java.util.stream.Collectors.toSet());
                                var actual = new java.util.HashSet<Object>();
                                for (Object value : lifecycle) {
                                    var entry = com.prreview.common.json.Json.map(value);
                                    assertTrue(actual.add(entry.get("candidateId")));
                                    assertEquals("incomplete-historical-input", entry.get("status"));
                                    if (String.valueOf(entry.get("detail")).contains("could not be associated"))
                                        unmatched++;
                                    var original = com.prreview.common.json.Json.map(entry.get("original"));
                                    if ("evidence-mismatch".equals(original.get("replayUnmatchedReason")))
                                        evidenceMismatch++;
                                }
                                assertEquals(expected, actual);
                            }
                        }
                        assertEquals(38, total);
                        assertEquals(23, claims);
                        assertEquals(38, classificationsMissing);
                        System.out.println("Historical corpus: " + total + " accounted; claims=" + claims
                                + "; classifications missing=" + classificationsMissing + "; unmatched=" + unmatched
                                + "; observed evidence mismatches=" + evidenceMismatch + "; repeated deliveries=0");
                    } finally {
                        server.stop(0);
                    }
                }));
    }

    private static com.sun.net.httpserver.HttpServer fixtureProvider() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Object response = switch (exchange.getRequestURI().getPath()) {
                case "/api/version" -> Map.of("version", "synthetic");
                case "/api/show" -> Map.of("details", Map.of(), "capabilities", List.of("thinking"));
                case "/api/tags" -> Map.of("models", List.of());
                case "/api/chat" -> Map.of("done", true, "done_reason", "stop",
                        "message", Map.of("content", com.prreview.common.json.Json.write(Map.of(
                                "decisions", List.of(Map.of("index", 0, "verdict", "uncertain",
                                        "reason", "Insufficient evidence", "claimType", "other",
                                        "claimNature", "runtime", "occurrences", List.of(),
                                        "runtimeEvidence", List.of(), "counterEvidence", List.of(),
                                        "causalExplanation", Map.of("trigger", "", "executionPath", "", "effect", "")))))),
                        "prompt_eval_count", 1, "eval_count", 1);
                default -> throw new AssertionError("Unexpected provider endpoint");
            };
            byte[] bytes = com.prreview.common.json.Json.write(response)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        return server;
    }

    @Test
    void captureValidationRejectsDeletedFilesWithoutRewritingReference(
            @org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path original = Path.of(System.getProperty("user.dir"), "fixtures", "phase2", "deleted-authorization-check");
        try (var files = java.nio.file.Files.walk(original)) {
            for (Path file : files.toList()) {
                Path target = dir.resolve(original.relativize(file).toString());
                if (java.nio.file.Files.isDirectory(file)) java.nio.file.Files.createDirectories(target);
                else java.nio.file.Files.copy(file, target);
            }
        }
        var snapshot = new ReviewReplay.FixtureChangeSource(dir, null).snapshot();
        Path captured = dir.resolve("head").resolve(snapshot.files().getFirst().path());
        var change = snapshot.files().getFirst();
        String manifest = com.prreview.common.json.Json.write(java.util.Map.of(
                "repository", snapshot.repository(), "number", snapshot.number(),
                "baseSha", snapshot.baseSha(), "headSha", snapshot.headSha(), "changedFiles", 1,
                "additions", change.additions(), "deletions", change.deletions()));
        Path reference = dir.resolve("capture-manifest.json");
        assertThrows(java.io.IOException.class,
                () -> ReviewReplay.main(new String[] {"--validate-integrity", dir.toString()}));
        java.nio.file.Files.writeString(reference, manifest);
        assertThrows(java.io.IOException.class, () -> new ReviewReplay.FixtureChangeSource(dir, null));
        ReviewReplay.FixtureChangeSource.initializeIntegrity(dir);
        Path integrity = dir.resolve("capture-integrity-v1.json");
        byte[] baseline = java.nio.file.Files.readAllBytes(integrity);
        new ReviewReplay.FixtureChangeSource(dir, null);
        assertEquals(manifest, java.nio.file.Files.readString(reference));
        assertArrayEquals(baseline, java.nio.file.Files.readAllBytes(integrity));
        java.nio.file.Files.delete(reference);
        assertThrows(java.io.IOException.class, () -> new ReviewReplay.FixtureChangeSource(dir, null));
        assertArrayEquals(baseline, java.nio.file.Files.readAllBytes(integrity));
        java.nio.file.Files.writeString(reference, manifest);
        java.nio.file.Files.writeString(reference, manifest.replace(snapshot.repository(), "wrong/repository"));
        assertThrows(java.io.IOException.class, () -> new ReviewReplay.FixtureChangeSource(dir, null));
        assertArrayEquals(baseline, java.nio.file.Files.readAllBytes(integrity));
        java.nio.file.Files.writeString(reference, manifest);
        for (String sha : List.of(snapshot.baseSha(), snapshot.headSha())) {
            java.nio.file.Files.writeString(reference, manifest.replace(sha, "f".repeat(40)));
            assertThrows(java.io.IOException.class, () -> new ReviewReplay.FixtureChangeSource(dir, null));
            assertArrayEquals(baseline, java.nio.file.Files.readAllBytes(integrity));
        }
        java.nio.file.Files.writeString(reference, manifest);
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(java.nio.file.Files.readAllBytes(captured)));
        String badHash = new String(baseline, java.nio.charset.StandardCharsets.UTF_8)
                .replace(hash, "0".repeat(64));
        java.nio.file.Files.writeString(integrity, badHash);
        assertThrows(java.io.IOException.class, () -> new ReviewReplay.FixtureChangeSource(dir, null));
        assertEquals(badHash, java.nio.file.Files.readString(integrity));
        java.nio.file.Files.write(integrity, baseline);
        byte[] originalContent = java.nio.file.Files.readAllBytes(captured);
        java.nio.file.Files.writeString(captured, "modified");
        assertThrows(java.io.IOException.class, () -> new ReviewReplay.FixtureChangeSource(dir, null));
        assertArrayEquals(baseline, java.nio.file.Files.readAllBytes(integrity));
        java.nio.file.Files.write(captured, originalContent);
        Path extra = dir.resolve("tree").resolve("unexpected.txt");
        java.nio.file.Files.createDirectories(extra.getParent());
        java.nio.file.Files.writeString(extra, "unexpected");
        assertThrows(java.io.IOException.class, () -> new ReviewReplay.FixtureChangeSource(dir, null));
        assertArrayEquals(baseline, java.nio.file.Files.readAllBytes(integrity));
        java.nio.file.Files.delete(extra);
        java.nio.file.Files.delete(captured);
        assertThrows(java.io.IOException.class, () -> new ReviewReplay.FixtureChangeSource(dir, null));
        assertEquals(manifest, java.nio.file.Files.readString(reference));
        assertArrayEquals(baseline, java.nio.file.Files.readAllBytes(integrity));
        assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> ReviewReplay.FixtureChangeSource.initializeIntegrity(dir));
    }

    @Test
    void fixtureSourceRestrictsReadsToDeclaredPinnedCommits() throws Exception {
        Path root = Path.of(System.getProperty("user.dir"), "fixtures", "phase2");
        var source = new ReviewReplay.FixtureChangeSource(
                root.resolve("deleted-authorization-check"), null);
        var snapshot = source.snapshot();
        assertEquals(1, snapshot.files().size());
        var change = snapshot.files().getFirst();
        assertEquals("modified", change.status());
        assertTrue(change.patchComplete());
        assertTrue(source.fileAtCommit(snapshot.baseSha(), change.path()).contains("RequiresRole"));
        assertFalse(source.fileAtCommit(snapshot.headSha(), change.path()).contains("RequiresRole"));
        assertThrows(IllegalArgumentException.class,
                () -> source.fileAtCommit("3333333333333333333333333333333333333333", change.path()));
    }

    @Test
    void frozenFindingsAreRoutedToTheSemanticBatchCarryingTheCitedLine(@org.junit.jupiter.api.io.TempDir Path dir)
            throws Exception {
        var proposal = java.util.Map.of("file", "a.ts", "line", 7, "severity", "HIGH", "explanation", "e",
                "claim", "x fails under y", "evidence", "x", "evidenceSide", "head",
                "claimType", "other", "claimNature", "runtime");
        var report = java.util.Map.of("model", "m", "findings", java.util.List.of(proposal),
                "rejectedFindings", java.util.List.of(java.util.Map.of("candidate",
                        java.util.Map.of("file", "b.ts", "line", 3, "severity", "LOW", "explanation", "f",
                                "evidence", "y"))));
        Path file = dir.resolve("report.json");
        java.nio.file.Files.writeString(file, com.prreview.common.json.Json.write(report));
        var model = ReviewReplay.frozenFindings(java.util.List.of(file));
        String batchOne = com.prreview.common.json.Json.write(java.util.Map.of("files", java.util.List.of(
                java.util.Map.of("path", "a.ts", "addedLines", java.util.Map.of("7", "x"), "removedLines", java.util.Map.of()))));
        String batchTwo = com.prreview.common.json.Json.write(java.util.Map.of("files", java.util.List.of(
                java.util.Map.of("path", "a.ts", "addedLines", java.util.Map.of("7", "x"), "removedLines", java.util.Map.of()),
                java.util.Map.of("path", "b.ts", "addedLines", java.util.Map.of("3", "y"), "removedLines", java.util.Map.of()))));
        var first = com.prreview.common.json.Json.list(com.prreview.common.json.Json.object(
                model.generate("", batchOne, java.util.Map.of()).content()).get("findings"));
        assertEquals(1, first.size());
        // Each proposal is delivered once: the second batch only receives the unassigned b.ts proposal.
        var second = com.prreview.common.json.Json.list(com.prreview.common.json.Json.object(
                model.generate("", batchTwo, java.util.Map.of()).content()).get("findings"));
        assertEquals(1, second.size());
        assertEquals("b.ts", com.prreview.common.json.Json.map(second.getFirst()).get("file"));
        assertEquals("x fails under y", com.prreview.common.json.Json.map(first.getFirst()).get("claim"));
        assertEquals("runtime", com.prreview.common.json.Json.map(first.getFirst()).get("claimNature"));
        assertTrue(com.prreview.common.json.Json.map(first.getFirst()).containsKey("candidateId"));
        assertEquals(report.get("findings") instanceof java.util.List<?> originals ? originals.getFirst() : null,
                com.prreview.common.json.Json.map(first.getFirst()).get("originalCandidate"));
        assertEquals(com.prreview.common.json.Json.map(
                        com.prreview.common.json.Json.map(java.util.List.copyOf(
                                (java.util.List<?>) report.get("rejectedFindings")).getFirst()).get("candidate")),
                com.prreview.common.json.Json.map(second.getFirst()).get("originalCandidate"));
    }

    @Test
    void frozenReplayRoutesLineLabelledEvidenceUsingProductionMatching(
            @org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path file = dir.resolve("report.json");
        java.nio.file.Files.writeString(file, com.prreview.common.json.Json.write(Map.of(
                "model", "m", "findings", List.of(Map.of("file", "a.ts", "line", 7,
                        "severity", "HIGH", "explanation", "e", "evidence", "Line 7: x")))));
        var model = ReviewReplay.frozenFindings(List.of(file));
        String input = com.prreview.common.json.Json.write(Map.of("files", List.of(
                Map.of("path", "a.ts", "addedLines", Map.of("7", "x"), "removedLines", Map.of()))));
        assertEquals(1, com.prreview.common.json.Json.list(com.prreview.common.json.Json.object(
                model.generate("", input, Map.of()).content()).get("findings")).size());
        assertTrue(model.outstandingCandidates().isEmpty());
    }

    @Test
    void multiFileFixtureEnumeratesBothRelatedNewFiles() throws Exception {
        Path root = Path.of(System.getProperty("user.dir"), "fixtures", "phase2");
        var source = new ReviewReplay.FixtureChangeSource(root.resolve("cross-file-price-units"), null);
        var snapshot = source.snapshot();
        assertEquals(2, snapshot.files().size());
        assertTrue(snapshot.files().stream()
                .allMatch(change -> change.patchComplete() && change.status().equals("added")));
    }

    @Test
    void filteredReplayMarksSubsetCoverageAndPreservesOriginalSnapshotIdentity() throws Exception {
        Path root = Path.of(System.getProperty("user.dir"), "fixtures", "phase2");
        var source = new ReviewReplay.FixtureChangeSource(
                root.resolve("cross-file-price-units"), java.util.Set.of("src/demo/PriceCatalog.java"));
        var snapshot = source.snapshot();
        assertFalse(snapshot.enumerationComplete());
        assertEquals(2, snapshot.expectedFiles());
        assertEquals(1, snapshot.files().size());
        assertEquals("dddddddddddddddddddddddddddddddddddddddd", snapshot.headSha());
        assertEquals("cccccccccccccccccccccccccccccccccccccccc", snapshot.baseSha());
    }

    @Test
    void frozenReportRejectsRepositoryShaAndPrMismatch(@org.junit.jupiter.api.io.TempDir Path dir)
            throws Exception {
        Path root = Path.of(System.getProperty("user.dir"), "fixtures", "phase2");
        var source = new ReviewReplay.FixtureChangeSource(
                root.resolve("cross-file-price-units"), null);
        var snapshot = source.snapshot();
        Path report = dir.resolve("wrong-binding.json");
        java.nio.file.Files.writeString(report, com.prreview.common.json.Json.write(java.util.Map.of(
                "repository", "wrong/repo", "number", snapshot.number(),
                "baseSha", snapshot.baseSha(), "headSha", snapshot.headSha())));
        assertThrows(java.io.IOException.class,
                () -> ReviewReplay.validateFrozenSnapshot(java.util.List.of(report), snapshot));
    }

    @Test
    void frozenCorpusAccountsForEveryOriginalCandidateExactlyOnce(@org.junit.jupiter.api.io.TempDir Path dir)
            throws Exception {
        var findings = new java.util.ArrayList<java.util.Map<String, Object>>();
        for (int i = 0; i < 38; i++) {
            findings.add(java.util.Map.of(
                    "candidateId", "candidate-" + i,
                    "file", "a.ts",
                    "line", i + 1,
                    "severity", "MEDIUM",
                    "claim", "Candidate " + i + " fails under the same trigger.",
                    "explanation", "Frozen explanation " + i,
                    "evidence", "line-" + i,
                    "evidenceSide", "head",
                    "claimType", "other",
                    "claimNature", "runtime"));
        }
        Path file = dir.resolve("stage-b.json");
        java.nio.file.Files.writeString(file, com.prreview.common.json.Json.write(
                java.util.Map.of("model", "fixture", "repository", "offline/repo",
                        "baseSha", "a".repeat(40), "headSha", "b".repeat(40),
                        "number", 1, "findings", findings)));
        var model = ReviewReplay.frozenFindings(java.util.List.of(file));
        var ids = new java.util.HashSet<String>();
        for (int i = 0; i < 38; i++) {
            String batch = com.prreview.common.json.Json.write(java.util.Map.of("files",
                    java.util.List.of(java.util.Map.of("path", "a.ts",
                            "addedLines", java.util.Map.of(String.valueOf(i + 1), "line-" + i),
                            "removedLines", java.util.Map.of()))));
            var selected = com.prreview.common.json.Json.list(com.prreview.common.json.Json.object(
                    model.generate("", batch, java.util.Map.of()).content()).get("findings"));
            assertEquals(1, selected.size());
            ids.add(com.prreview.common.json.Json.text(com.prreview.common.json.Json.map(selected.getFirst()), "candidateId"));
        }
        assertEquals(38, ids.size());
        assertEquals(38, findings.size());
        assertEquals(0, model.outstandingCandidates().size());
    }
}
