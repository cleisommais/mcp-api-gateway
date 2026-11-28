package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;
import com.prreview.common.json.Json;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CandidateContextTest {
    @Test void alwaysIncludesLocationContextForPunctuationOnlyEvidence() throws Exception {
        String file = "// filler\n".repeat(300) + "if (\n  enabled &&\n  [\n    'ready'\n  ].includes(state)\n) return true;\n";
        var reader = new CandidateContext(path -> file);
        var candidate = Map.<String, Object>of("file", "a.ts", "line", 303, "evidence", "  [", "explanation", "Syntax error");
        String input = reader.input("{}", List.of(candidate), 2000);
        var head = Json.map(Json.map(Json.object(input).get("pinnedHeadContext")).get("a.ts"));
        assertEquals(false, head.get("complete"));
        assertTrue(head.get("locations").toString().contains("301: if ("));
        assertTrue(head.get("locations").toString().contains("305:   ].includes(state)"));
        var invalid = new LinkedHashMap<>(candidate); invalid.put("line", 999);
        assertThrows(java.io.IOException.class, () -> reader.input("{}", List.of(invalid), 2000));
    }

    @Test void includesMatchingPinnedContractBeforeOptionalHeadContext() throws Exception {
        String contract = Json.write(Map.of("paths", Map.of("/bookings", Map.of("post", Map.of(
                "operationId", "confirmBooking", "responses", Map.of("200", Map.of("description", "Idempotent replay"),
                        "201", Map.of("description", "Created")))))));
        var reader = new CandidateContext(path -> path.equals("contracts/openapi.json") ? contract : "status === 200\n" + "// unrelated\n".repeat(1000),
                List.of("contracts/openapi.json"));
        String input = reader.input("{}", List.of(Map.of("file", "a.ts", "line", 1, "evidence", "status === 200",
                "explanation", "confirmBooking expects replay for 201")), 2000);
        assertTrue(input.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 2000);
        var operation = Json.map(Json.map(Json.list(Json.object(input).get("pinnedContractOperations")).getFirst()).get("operation"));
        assertEquals("Idempotent replay", Json.map(Json.map(operation.get("responses")).get("200")).get("description"));
    }

    @Test void includesRemoteDefinitionsWithoutDroppingThePinnedPatchAndCachesReads() throws Exception {
        var reads = new AtomicInteger();
        String file = "convertStateError(error);\n".repeat(6) + "unrelated\n".repeat(1500)
                + "function convertStateError(error) {\n throw error;\n}\n";
        var reader = new CandidateContext(path -> { reads.incrementAndGet(); return file; });
        String change = Json.write(Map.of("files", List.of(Map.of("path", "a.ts", "patch", "+convertStateError(error);"))));
        var candidates = List.of(Map.of("file", "a.ts", "line", 1, "evidence", "convertStateError(error);", "explanation", "convertStateError swallows the error"));
        for (int i = 0; i < 2; i++) {
            String input = reader.input(change, candidates, 3000);
            assertTrue(input.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 3000);
            var payload = Json.object(input);
            assertEquals(Json.object(change), payload.get("change"));
            var head = Json.map(Json.map(payload.get("pinnedHeadContext")).get("a.ts"));
            assertEquals(false, head.get("complete"));
            assertTrue(head.toString().contains("throw error;"));
        }
        assertEquals(1, reads.get());
    }

    @Test void usesCompleteHeadWhenItFits() throws Exception {
        var reader = new CandidateContext(path -> "const CustomerOrigin = 'Origin';");
        String input = reader.input("{}", List.of(Map.of("file", "a.ts", "line", 1, "evidence", "const CustomerOrigin = 'Origin';", "explanation", "Reference check")), 2000);
        var head = Json.map(Json.map(Json.object(input).get("pinnedHeadContext")).get("a.ts"));
        assertEquals(true, head.get("complete"));
        assertEquals("const CustomerOrigin = 'Origin';", head.get("content"));
    }

    @Test void rejectsLeakedControlTokensInPublishedProse() {
        assertTrue(ReviewEngine.controlText("Need proper JSON. <|channel|>analysis"));
        assertThrows(IllegalArgumentException.class, () -> ReviewEngine.validateRoot(Map.of(
                "summary", "ok", "findings", List.of(), "changeDescription", "<think>internal</think>")));
        assertFalse(ReviewEngine.controlText("Adds booking confirmation and notification delivery."));
    }
}
