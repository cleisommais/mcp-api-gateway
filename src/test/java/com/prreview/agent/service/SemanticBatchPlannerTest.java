package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.prreview.domain.model.FileChange;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SemanticBatchPlannerTest {
    @Test
    void identifiesChangedTypeScriptRelativeImportsAndTestPairsAsHeuristics() {
        var files = List.of(
                changed("src/app/user.controller.ts"),
                changed("src/app/user.service.ts"),
                changed("src/app/user.service.spec.ts"));
        var heads = Map.of(
                "src/app/user.controller.ts", "import { UserService } from './user.service';",
                "src/app/user.service.ts", "export class UserService {}",
                "src/app/user.service.spec.ts", "describe('UserService', () => {});");
        var planner = new SemanticBatchPlanner(files, heads);

        assertEquals("heuristic-js-relative-import",
                planner.relationship("src/app/user.controller.ts", "src/app/user.service.ts"));
        assertEquals("heuristic-test-name",
                planner.relationship("src/app/user.service.ts", "src/app/user.service.spec.ts"));
    }

    @Test
    void recognizesRelativeImportButExcludesUnsupportedSqlFiles() {
        var files = List.of(changed("src/app/main.ts"), changed("src/app/other.ts"),
                changed("src/db/schema.sql"));
        var planner = new SemanticBatchPlanner(files, Map.of(
                "src/app/main.ts", "import { Other } from './other';",
                "src/app/other.ts", "export class Other {}"));

        assertEquals("heuristic-js-relative-import",
                planner.relationship("src/app/main.ts", "src/app/other.ts"));
        assertEquals("", planner.relationship("src/app/main.ts", "src/db/schema.sql"));
    }

    private static FileChange changed(String path) {
        return new FileChange(path, "modified", "", true, 0, 0, "source");
    }
}
