package com.prreview.agent.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.port.ReviewModel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CleanReviewAuditorTest {
    @Test
    void normalDiscoveryIsNotPreconstrainedByCleanAuditButAuditMustFit() throws Exception {
        var auditCalls = new AtomicInteger();
        ReviewModel primary = new ReviewModel() {
            public String name() { return "primary"; }
            public InputBudget inputBudget(String s, String i, Map<String, Object> schema) {
                return new InputBudget(32768, 8192, 1024, 22000);
            }
            public ModelGeneration generate(String s, String i, Map<String, Object> schema) {
                return new ModelGeneration("{\"summary\":\"clean\",\"findings\":[]}", 0, 0, 0);
            }
        };
        ReviewModel audit = new ReviewModel() {
            public String name() { return "audit"; }
            public InputBudget inputBudget(String s, String i, Map<String, Object> schema) {
                return new InputBudget(32768, 12288, 1024, 22000);
            }
            public ModelGeneration generate(String s, String i, Map<String, Object> schema) {
                auditCalls.incrementAndGet();
                return new ModelGeneration("{\"summary\":\"clean\",\"findings\":[]}", 0, 0, 0);
            }
        };
        var auditor = new CleanReviewAuditor(primary, audit);
        String context = context("src/Auth.java");
        assertTrue(auditor.inputBudget("s", context, Map.of()).fits());
        assertThrows(ReviewModel.RequestTooLarge.class, () -> auditor.generate("s", context, Map.of()));
        assertEquals(0, auditCalls.get());
    }

    private static ReviewModel model(String name, AtomicInteger calls) throws Exception {
        String output = Json.write(Map.of("summary", "No findings", "findings", List.of()));
        return new ReviewModel() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public ModelGeneration generate(
                    String system, String input, Map<String, Object> schema) {
                calls.incrementAndGet();
                return new ModelGeneration(output, 1, 1, 1);
            }
        };
    }

    private static String context(String path) throws Exception {
        return Json.write(Map.of("files", List.of(Map.of("path", path))));
    }

    @Test
    void skipsCleanAuditOnlyForExplicitLowRiskFiles() throws Exception {
        for (String path : List.of(
                "README.md",
                "docs/evaluation/README.md",
                "src/app/example.spec.ts",
                "test/helper.mjs",
                "test/example.test.mjs",
                "package-lock.json",
                "contracts/contract.lock.json")) {
            var primaryCalls = new AtomicInteger();
            var auditCalls = new AtomicInteger();
            var auditor = new CleanReviewAuditor(
                    model("primary", primaryCalls),
                    model("audit", auditCalls));

            auditor.generate("review", context(path), Map.of());
            var report = new java.util.LinkedHashMap<String, Object>();
            auditor.annotate(report);

            assertEquals(1, primaryCalls.get(), path);
            assertEquals(0, auditCalls.get(), path);
            assertEquals(
                    "skipped",
                    Json.map(Json.list(Json.map(report.get("cleanReviewAudit")).get("batches"))
                            .getFirst()).get("status"),
                    path);
        }
    }

    @Test
    void retainsCleanAuditForExecutableChangesAndUnknownContext() throws Exception {
        for (String input : List.of(
                context("src/auth/Guard.java"),
                "{}")) {
            var primaryCalls = new AtomicInteger();
            var auditCalls = new AtomicInteger();
            var auditor = new CleanReviewAuditor(
                    model("primary", primaryCalls),
                    model("audit", auditCalls));

            auditor.generate("review", input, Map.of());

            assertEquals(1, primaryCalls.get());
            assertEquals(1, auditCalls.get());
        }
    }
}
