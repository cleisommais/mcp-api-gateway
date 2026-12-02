package com.prreview.tools.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class Phase2CorpusTest {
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
