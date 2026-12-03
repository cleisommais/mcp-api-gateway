package com.prreview.tools.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class Phase2CorpusTest {
    @Test
    void cleanControlInsertionMatchesPinnedFiles() throws Exception {
        Path fixture = Path.of("fixtures", "phase2", "clean-positive-count");
        var files = Json.list(Json.read(Files.readString(fixture.resolve("files.json")),
                new io.modelcontextprotocol.json.TypeRef<Object>() {}));
        var file = Json.map(files.getFirst());
        var patch = Json.text(file, "patch").lines().toList();
        var hunk = java.util.regex.Pattern.compile("@@ -(\\d+),0 \\+(\\d+),(\\d+) @@").matcher(patch.getFirst());
        assertTrue(hunk.matches());
        int baseLine = Integer.parseInt(hunk.group(1));
        int headLine = Integer.parseInt(hunk.group(2));
        int count = Integer.parseInt(hunk.group(3));
        String path = Json.text(file, "filename");
        var base = Files.readAllLines(fixture.resolve("base").resolve(path));
        var head = Files.readAllLines(fixture.resolve("head").resolve(path));
        assertEquals(baseLine + 1, headLine);
        assertEquals(patch.size() - 1, count);
        assertEquals(base.subList(0, baseLine), head.subList(0, headLine - 1));
        for (int i = 0; i < count; i++)
            assertEquals(patch.get(i + 1).substring(1), head.get(headLine - 1 + i));
        assertEquals(base.subList(baseLine, base.size()), head.subList(headLine - 1 + count, head.size()));
    }

    @Test
    void arrayBoundaryDiffCoordinatesMatchPinnedFiles() throws Exception {
        Path fixture = Path.of("fixtures", "phase2", "single-array-boundary");
        var files = Json.list(Json.read(Files.readString(fixture.resolve("files.json")),
                new io.modelcontextprotocol.json.TypeRef<Object>() {}));
        var file = Json.map(files.getFirst());
        var lines = Json.text(file, "patch").lines().toList();
        var hunk = java.util.regex.Pattern.compile("@@ -(\\d+),1 \\+(\\d+),1 @@").matcher(lines.getFirst());
        assertTrue(hunk.matches());
        String path = Json.text(file, "filename");
        assertEquals(lines.get(1).substring(1),
                Files.readAllLines(fixture.resolve("base").resolve(path)).get(Integer.parseInt(hunk.group(1)) - 1));
        assertEquals(lines.get(2).substring(1),
                Files.readAllLines(fixture.resolve("head").resolve(path)).get(Integer.parseInt(hunk.group(2)) - 1));
    }

    @Test
    void smokeCorpusHasPinnedInventoryAndIsolatedHoldout() throws Exception {
        Path root = Path.of(System.getProperty("user.dir"), "fixtures", "phase2", "manifest.json");
        var manifest = Json.object(Files.readString(root));
        var partitions = Json.map(manifest.get("partitions"));
        assertFalse(Json.list(partitions.get("tuning")).isEmpty());
        assertFalse(Json.list(partitions.get("holdout")).isEmpty());

        for (Object value : Json.list(manifest.get("cases"))) {
            var testCase = Json.map(value);
            Path fixture = root.getParent().resolve(Json.text(testCase, "fixtureDirectory"));
            var pr = Json.object(Files.readString(fixture.resolve("pr.json")));
            var baseSha = Json.text(Json.map(pr.get("base")), "sha");
            var headSha = Json.text(Json.map(pr.get("head")), "sha");
            assertNotEquals(baseSha, headSha);
            for (Object fileValue : Json.list(Json.read(Files.readString(fixture.resolve("files.json")),
                    new io.modelcontextprotocol.json.TypeRef<Object>() {}))) {
                var file = Json.map(fileValue);
                String path = Json.text(file, "filename");
                String patch = Json.text(file, "patch");
                assertEquals(((Number) file.get("additions")).intValue(), count(patch, '+'), path);
                assertEquals(((Number) file.get("deletions")).intValue(), count(patch, '-'), path);
                if (!file.get("status").equals("removed"))
                    assertTrue(Files.isRegularFile(fixture.resolve("head").resolve(path)), path);
                if (!file.get("status").equals("added"))
                    assertTrue(Files.isRegularFile(fixture.resolve("base").resolve(path)), path);
            }
        }
    }

    private static long count(String patch, char prefix) {
        return patch.lines().filter(line -> !line.isEmpty() && line.charAt(0) == prefix).count();
    }
}
