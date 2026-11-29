package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.prreview.domain.model.PinnedFileExcerpt;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class CandidateExcerptTest {
    @Test
    void upToTwentyCandidatesUseBoundedIndependentRetrieval() throws Exception {
        var calls = new AtomicInteger();
        var reader = new CandidateContext(path -> { throw new IOException("large"); },
                (path, line, radius) -> {
                    calls.incrementAndGet();
                    return new PinnedFileExcerpt("b", path, "d",
                            List.of(new PinnedFileExcerpt.Line(line, "x")));
                }, List.of(), List.of());
        var candidates = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 20; i++)
            candidates.add(Map.of("file", "f", "line", i + 1, "evidence", "x", "explanation", "x"));
        String input = reader.input("{}", candidates, 12000);
        assertTrue(input.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 12000);
        assertEquals(20, calls.get());
        assertTrue(reader.unavailableCandidateIndices().isEmpty());
        candidates.add(Map.of("file", "f", "line", 21, "evidence", "x", "explanation", "x"));
        assertThrows(IOException.class, () -> reader.input("{}", candidates, 12000));
        assertEquals(20, calls.get());
    }

    @Test
    void retriesOnlyTheOversizedNeighborhoodAtRadiusZero() throws Exception {
        var radii = new ArrayList<Integer>();
        var reader = new CandidateContext(path -> { throw new IOException("large"); },
                (path, line, radius) -> {
                    radii.add(radius);
                    return new PinnedFileExcerpt("b", path, "d", radius == 0
                            ? List.of(new PinnedFileExcerpt.Line(1, "x"))
                            : List.of(new PinnedFileExcerpt.Line(1, "x"),
                                    new PinnedFileExcerpt.Line(2, "large".repeat(1000))));
                }, List.of(), List.of());
        var candidate = Map.<String, Object>of("file", "f", "line", 1, "evidence", "x", "explanation", "x");
        String input = reader.input("{}", List.of(candidate), 1200);
        assertTrue(input.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 1200);
        assertEquals(List.of(2, 0), radii);
        assertFalse(reader.unavailableCandidate(0));
    }

    @Test
    void partialContextRechecksDecisionLocationsAndNeverProvesMissingCode() throws Exception {
        var calls = new AtomicInteger();
        var secondLine = new AtomicReference<>("same();");
        var reader = new CandidateContext(path -> { throw new IOException("too large"); },
                (path, line, radius) -> {
                    calls.incrementAndGet();
                    var lines = new ArrayList<PinnedFileExcerpt.Line>();
                    if (Math.abs(line - 1) <= radius) lines.add(new PinnedFileExcerpt.Line(1, "same();"));
                    if (Math.abs(line - 2) <= radius) lines.add(new PinnedFileExcerpt.Line(2, secondLine.get()));
                    return new PinnedFileExcerpt("b".repeat(40), path, "d".repeat(40), lines);
                }, List.of("contract.json"), List.of("file.java"));
        var candidate = Map.<String, Object>of("file", "file.java", "line", 1,
                "evidence", "same();", "explanation", "duplicate");
        var payload = Json.object(reader.input("{}", List.of(candidate), 4000));
        var head = Json.map(Json.map(payload.get("pinnedHeadContext")).get("file.java"));
        assertEquals(false, head.get("complete"));
        assertTrue(reader.usesExcerpt("file.java"));
        assertEquals(true, payload.get("contractContextIncomplete"));
        assertFalse(head.containsKey("symbols"));
        var locations = List.of(
                Map.of("file", "file.java", "line", 1, "column", 1, "text", "same();"),
                Map.of("file", "file.java", "line", 2, "column", 1, "text", "same();"));
        assertTrue(reader.verifyOccurrences(candidate, locations, payload));
        int afterDecision = calls.get();
        secondLine.set("changed();");
        assertFalse(reader.verifyOccurrences(candidate, locations, payload));
        assertTrue(calls.get() > afterDecision);
        assertThrows(IOException.class, () -> reader.hasUniqueExactLine("file.java", 1, 2, "same();"));
    }

    @Test
    void unavailableExcerptOrMismatchedCandidateRemainsFailure() {
        var missing = new CandidateContext(path -> { throw new IOException("large"); },
                (path, line, radius) -> { throw new IOException("unavailable"); }, List.of(), List.of());
        var candidate = Map.<String, Object>of("file", "f", "line", 1, "evidence", "x", "explanation", "x");
        assertThrows(IOException.class, () -> missing.input("{}", List.of(candidate), 4000));
        var mismatch = new CandidateContext(path -> { throw new IOException("large"); },
                (path, line, radius) -> new PinnedFileExcerpt("b", path, "d",
                        List.of(new PinnedFileExcerpt.Line(1, "different"))), List.of(), List.of());
        assertThrows(IOException.class, () -> mismatch.input("{}", List.of(candidate), 4000));
    }
}
