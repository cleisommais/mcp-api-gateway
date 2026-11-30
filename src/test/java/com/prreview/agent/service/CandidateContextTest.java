package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;
import com.prreview.common.json.Json;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CandidateContextTest {
    private static final String LARGE_CONTRACT = String.join("\n",
            "{",
            "  \"openapi\": \"3.1.0\",",
            "  \"paths\": {",
            "    \"/api/v1/bookings\": {",
            "      \"post\": {",
            "        \"operationId\": \"confirmBooking\",",
            "        \"responses\": {",
            "          \"201\": {",
            "            \"$ref\": \"#/components/responses/Confirmed\"",
            "          }",
            "        }",
            "      }",
            "    }",
            "  },",
            "  \"components\": {",
            "    \"responses\": {",
            "      \"Confirmed\": {",
            "        \"description\": \"Booking confirmed\"",
            "      }",
            "    }",
            "  }",
            "}");

    private static CandidateContext excerptContract(String contract, boolean search) {
        var lines = List.of(contract.split("\n", -1));
        var context = new CandidateContext(path -> {
                    if (path.equals("contracts/openapi.json")) throw new java.io.IOException("exceeds the context-read limit");
                    return "confirm();\n";
                }, (path, line, radius) -> {
                    var selected = new ArrayList<com.prreview.domain.model.PinnedFileExcerpt.Line>();
                    for (int i = Math.max(1, line - radius); i <= Math.min(lines.size(), line + radius); i++)
                        selected.add(new com.prreview.domain.model.PinnedFileExcerpt.Line(i, lines.get(i - 1)));
                    return new com.prreview.domain.model.PinnedFileExcerpt("h", path, "b".repeat(40), selected);
                }, List.of("contracts/openapi.json"), List.of("a.ts", "contracts/openapi.json"));
        if (search) context.setLineFinder((path, literals) -> {
            var matches = new ArrayList<com.prreview.domain.model.PinnedFileExcerpt.Line>();
            for (int i = 0; i < lines.size(); i++)
                if (literals.stream().anyMatch(lines.get(i)::contains))
                    matches.add(new com.prreview.domain.model.PinnedFileExcerpt.Line(i + 1, lines.get(i)));
            return new com.prreview.domain.model.PinnedLineMatches("h", path, "b".repeat(40), literals, matches, false);
        });
        return context;
    }

    private static final Map<String, Object> CONTRACT_CANDIDATE = Map.of("file", "a.ts", "line", 1,
            "evidence", "confirm();", "explanation", "confirmBooking returns 201 without a body");

    @Test void locatesOperationsInContractsAboveTheReadLimitFromVerifiedExcerpts() throws Exception {
        var payload = Json.object(excerptContract(LARGE_CONTRACT, true)
                .input("{}", List.of(CONTRACT_CANDIDATE), 20_000));
        var operations = Json.list(payload.get("pinnedContractOperations"));
        assertEquals(1, operations.size());
        var operation = Json.map(operations.getFirst());
        assertEquals("/api/v1/bookings", operation.get("path"));
        assertEquals("post", operation.get("method"));
        assertEquals("verified-excerpt", operation.get("source"));
        assertEquals(List.of(5, 12), operation.get("lines"));
        assertEquals("confirmBooking", Json.map(operation.get("operation")).get("operationId"));
        var reference = Json.map(Json.list(operation.get("resolvedReferences")).getFirst());
        assertEquals("#/components/responses/Confirmed", reference.get("ref"));
        assertEquals(Map.of("description", "Booking confirmed"), reference.get("definition"));
        assertNull(payload.get("contractContextIncomplete"));
        // The excerpt scope is stated explicitly; it is never presented as the whole contract.
        assertTrue(String.valueOf(payload.get("contractScope")).contains("cannot establish absence"));
    }

    @Test void largeContractWithUnresolvableReferenceOrNoSearchStaysIncomplete() throws Exception {
        var broken = LARGE_CONTRACT.replace("\"Confirmed\": {", "\"Other\": {");
        var unresolved = Json.object(excerptContract(broken, true).input("{}", List.of(CONTRACT_CANDIDATE), 20_000));
        assertEquals(1, Json.list(unresolved.get("pinnedContractOperations")).size());
        assertEquals(true, unresolved.get("contractContextIncomplete"));
        var unsearchable = Json.object(excerptContract(LARGE_CONTRACT, false).input("{}", List.of(CONTRACT_CANDIDATE), 20_000));
        assertEquals(List.of(), unsearchable.get("pinnedContractOperations"));
        assertEquals(true, unsearchable.get("contractContextIncomplete"));
    }

    @Test void reservesLateIncompleteMetadataBeforeSelectingOptionalContext() throws Exception {
        String evidence = "const value = FooSymbol();";
        String source = "import { FooSymbol } from 'external-package';\n" + evidence + "\n"
                + "// filler\n".repeat(2200);
        String change = Json.write(Map.of("files", List.of(Map.of(
                "path", "a.ts", "patch", "@@ -0,0 +1,2 @@\n+import { FooSymbol } from 'external-package';\n+" + evidence))));
        var candidate = Map.<String, Object>of("file", "a.ts", "line", 2, "evidence", evidence,
                "explanation", "FooSymbol fails");
        var legacyPayload = Map.of("change", Json.object(change), "candidates", List.of(candidate),
                "pinnedHeadContext", Map.of("a.ts", Map.of("complete", true, "content", source)),
                "pinnedRelatedContext", Map.of(), "pinnedContractOperations", List.of());
        int budget = Json.write(legacyPayload).getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 5;
        var reader = new CandidateContext(path -> source);

        String input = reader.input(change, List.of(candidate), budget);
        var payload = Json.object(input);
        var head = Json.map(Json.map(payload.get("pinnedHeadContext")).get("a.ts"));
        assertTrue(input.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= budget);
        assertEquals(Json.object(change), payload.get("change"));
        assertEquals(List.of(candidate), payload.get("candidates"));
        assertEquals(true, payload.get("relatedContextIncomplete"));
        assertEquals(false, head.get("complete"));
        assertTrue(head.get("locations").toString().contains("2: " + evidence));
    }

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
        var operationDefinition = Map.of(
                "operationId", "confirmBooking",
                "responses", Map.of(
                        "200", Map.of("$ref", "#/components/responses/Replay"),
                        "201", Map.of("description", "Created")));
        var contractDocument = Map.of(
                "paths", Map.of("/bookings", Map.of("post", operationDefinition)),
                "components", Map.of(
                        "responses", Map.of(
                                "Replay", Map.of(
                                        "description", "Idempotent replay",
                                        "content", Map.of(
                                                "application/json", Map.of(
                                                        "schema", Map.of(
                                                                "$ref", "#/components/schemas/BookingResult"))))),
                        "schemas", Map.of(
                                "BookingResult", Map.of(
                                        "type", "object",
                                        "properties", Map.of("replayed", Map.of("type", "boolean"))))));
        String contract = Json.write(contractDocument);
        var reader = new CandidateContext(path -> path.equals("contracts/openapi.json") ? contract : "status === 200\n" + "// unrelated\n".repeat(1000),
                List.of("contracts/openapi.json"));
        String input = reader.input("{}", List.of(Map.of("file", "a.ts", "line", 1, "evidence", "status === 200",
                "explanation", "confirmBooking expects replay for 201")), 2000);
        assertTrue(input.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 2000);
        var contractContext = Json.map(Json.list(Json.object(input).get("pinnedContractOperations")).getFirst());
        var operation = Json.map(contractContext.get("operation"));
        assertEquals(
                "#/components/responses/Replay",
                Json.map(Json.map(operation.get("responses")).get("200")).get("$ref"));
        assertTrue(contractContext.get("resolvedReferences").toString().contains("Idempotent replay"));
        assertTrue(input.contains("BookingResult"));
    }

    @Test void addsRelevantDeclarationsFromChangedRelativeImportsWithoutLeakingNarrative() throws Exception {
        String source = "import type { SettingsConflictPreview } from './settings-api';\n"
                + "type Preview = SettingsConflictPreview;\n";
        String dependency = "export interface SettingsConflictPreview {\n  revision: number;\n}\n";
        var reader = new CandidateContext(
                path -> path.equals("src/admin/admin-settings.ts") ? source : dependency,
                List.of(),
                List.of("src/admin/settings-api.ts"));
        var original = Map.<String, Object>of(
                "file", "src/admin/admin-settings.ts",
                "line", 2,
                "evidence", "type Preview = SettingsConflictPreview;",
                "severity", "HIGH",
                "explanation", "The SettingsConflictPreview type is undefined");
        var blind = Map.<String, Object>of(
                "file", "src/admin/admin-settings.ts",
                "line", 2,
                "evidence", "type Preview = SettingsConflictPreview;",
                "claim", "Using this type prevents the module from compiling.");

        String input = reader.input(
                "{}",
                List.of(blind),
                5000,
                List.of(original));
        var payload = Json.object(input);
        assertFalse(input.contains("The SettingsConflictPreview type is undefined"));
        assertTrue(payload.get("pinnedRelatedContext").toString().contains("revision: number"));
        assertTrue(payload.get("pinnedRelatedContext").toString().contains("settings-api.ts"));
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
        var payload = Json.object(input);
        assertFalse(payload.containsKey("relatedContextIncomplete"));
        assertFalse(payload.containsKey("contractContextIncomplete"));
        var head = Json.map(Json.map(payload.get("pinnedHeadContext")).get("a.ts"));
        assertEquals(true, head.get("complete"));
        assertEquals("const CustomerOrigin = 'Origin';", head.get("content"));
    }

    @Test void runtimeLocationsCanReferenceExecutableCodeInTestFiles() throws Exception {
        var reader = new CandidateContext(path -> "runHarness();");
        var candidate = Map.of("file", "HarnessTest.java", "line", 1, "evidence", "runHarness();",
                "explanation", "The harness fails.");
        var payload = Json.object(reader.input("{}", List.of(candidate), 2000));
        assertTrue(reader.verifyRuntimeEvidence(
                List.of(Map.of("file", "HarnessTest.java", "line", 1, "column", 1, "text", "runHarness();")),
                payload));
        assertFalse(reader.verifyRuntimeEvidence(
                List.of(Map.of("file", "HarnessTest.java", "line", 1, "column", 1, "text", "removedAssertion();")),
                payload));
    }

    @Test void rejectsLeakedControlTokensInPublishedProse() {
        assertTrue(ReviewEngine.controlText("Need proper JSON. <|channel|>analysis"));
        assertThrows(IllegalArgumentException.class, () -> ReviewEngine.validateRoot(Map.of(
                "summary", "ok", "findings", List.of(), "changeDescription", "<think>internal</think>")));
        assertFalse(ReviewEngine.controlText("Adds booking confirmation and notification delivery."));
    }
}
