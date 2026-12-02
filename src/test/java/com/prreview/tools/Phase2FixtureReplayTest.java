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
    void multiFileFixtureEnumeratesBothRelatedNewFiles() throws Exception {
        Path root = Path.of(System.getProperty("user.dir"), "fixtures", "phase2");
        var source = new ReviewReplay.FixtureChangeSource(root.resolve("cross-file-price-units"), null);
        var snapshot = source.snapshot();
        assertEquals(2, snapshot.files().size());
        assertTrue(snapshot.files().stream()
                .allMatch(change -> change.patchComplete() && change.status().equals("added")));
    }
}
