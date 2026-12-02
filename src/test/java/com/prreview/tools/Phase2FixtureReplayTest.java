package com.prreview.tools;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class Phase2FixtureReplayTest {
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
                "evidence", "x", "evidenceSide", "head");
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
}
