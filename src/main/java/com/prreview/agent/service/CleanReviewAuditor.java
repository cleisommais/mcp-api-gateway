package com.prreview.agent.service;

import com.prreview.common.json.Json;
import com.prreview.agent.provider.OllamaModelClient;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.port.ReviewModel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Adds a second pass for zero-candidate executable changes. */
final class CleanReviewAuditor implements ReviewModel.Delegating {
    static final String VERSION = "clean-review-audit-v4";
    private static final String INSTRUCTION =
            """

Perform a second-pass correctness audit before concluding this change has no findings.
Trace changed control flow with concrete inputs, including boundary and empty inputs.
For newly added files, all supplied added lines are introduced code and must be reviewed.
Check that changed conditions, indexing, arithmetic and interactions preserve valid behavior.
Report only demonstrable introduced failures; a correct change still returns no findings.
Establish expected behavior from supplied code, callers or an explicit contract before calling
a concrete input a failure. Do not invent requirements for null handling or numeric range.
Language-defined arithmetic such as Java int wraparound alone is not evidence of a defect;
report it only when supplied behavior or requirements establish that overflow is incorrect.
Use the original exact addedLines mapping for every finding and follow the same output schema.
""";
    private final ReviewModel delegate, auditModel, retryModel;
    private final List<Map<String, Object>> batches = new ArrayList<>();
    private boolean reducedAfterIncomplete;

    CleanReviewAuditor(ReviewModel delegate, ReviewModel auditModel) {
        this(delegate, auditModel, null);
    }

    CleanReviewAuditor(ReviewModel delegate, ReviewModel auditModel, ReviewModel retryModel) {
        this.delegate = delegate;
        this.auditModel = auditModel;
        this.retryModel = retryModel;
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public ReviewModel delegate() {
        return delegate;
    }

    @Override
    public InputBudget inputBudget(String system, String context, Map<String, Object> schema) throws Exception {
        return delegate.inputBudget(system, context, schema);
    }

    @Override
    public ModelGeneration generate(String system, String context, Map<String, Object> schema)
            throws Exception {
        var first = delegate.generate(system, context, schema);
        var output = Json.object(first.content());
        ReviewEngine.validateRoot(output);
        // Malformed initial output must reach the normal validation failure, never be hidden.
        if (!(output.get("summary") instanceof String)
                || (output.size() != 2 && output.size() != 3)
                || !(output.get("findings") instanceof List<?> candidates)
                || !candidates.isEmpty()) return first;
        var audit = new java.util.LinkedHashMap<String, Object>();
        if (onlyLowRiskFiles(context)) {
            audit.put("status", "skipped");
            audit.put("reason", "low-risk-file-policy");
            batches.add(audit);
            return first;
        }
        audit.put("status", "incomplete");
        audit.put("strategy", reducedAfterIncomplete ? "lower-thinking-after-prior-output-limit" : "configured");
        batches.add(audit);
        // Exceptions deliberately propagate: an uncompleted audit cannot produce a clean review.
        ModelGeneration second;
        try {
            second = generateAudit(reducedAfterIncomplete ? retryModel : auditModel, system, context, schema);
        } catch (OllamaModelClient.IncompleteGeneration incomplete) {
            if (retryModel == null || reducedAfterIncomplete) throw incomplete;
            reducedAfterIncomplete = true;
            audit.put("retry", "lower-thinking-after-output-limit");
            second = generateAudit(retryModel, system, context, schema);
        }
        ReviewEngine.validateRoot(Json.object(second.content()));
        audit.put("status", "completed");
        audit.put("findings", Json.list(Json.object(second.content()).get("findings")).size());
        return new ModelGeneration(
                second.content(),
                first.durationMillis() + second.durationMillis(),
                first.promptTokens() + second.promptTokens(),
                first.outputTokens() + second.outputTokens());
    }

    private ModelGeneration generateAudit(ReviewModel audit, String system, String context,
            Map<String, Object> schema) throws Exception {
        var budget = audit.inputBudget(system + INSTRUCTION, context, schema);
        if (budget != null && !budget.fits()) throw new ReviewModel.RequestTooLarge();
        return audit.generate(system + INSTRUCTION, context, schema);
    }

    void annotate(Map<String, Object> report) {
        report.put(
                "cleanReviewAudit",
                Map.of(
                        "version",
                        VERSION,
                        "batches",
                        List.copyOf(batches),
                        "adaptedAfterIncomplete",
                        reducedAfterIncomplete,
                        "scope",
                                "Second correctness pass on zero-candidate executable changes; explicitly"
                                        + " low-risk documentation, tests, and lockfiles may be skipped;"
                                        + " not a guarantee of no missed defects"));
    }

    private static boolean onlyLowRiskFiles(String context) {
        try {
            var files = Json.list(Json.object(context).get("files"));
            return !files.isEmpty()
                            && files.stream()
                                    .allMatch(
                                            value -> {
                                                Object rawPath = Json.map(value).get("path");
                                                return rawPath instanceof String path && lowRiskPath(path);
                                            });
        } catch (java.io.IOException | IllegalArgumentException malformedContext) {
            return false;
        }
    }

    private static boolean lowRiskPath(String path) {
        String normalized = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        if (name.endsWith(".md")
                        || name.endsWith(".mdx")
                        || name.endsWith(".rst")
                        || name.endsWith(".adoc")
                        || normalized.startsWith("docs/")
                        || normalized.contains("/docs/")) return true;
        if (normalized.startsWith("test/")
                        || normalized.startsWith("tests/")
                        || normalized.startsWith("__tests__/")
                        || normalized.contains("/test/")
                        || normalized.contains("/tests/")
                        || normalized.contains("/__tests__/")
                        || normalized.contains("/__snapshots__/")
                        || name.contains(".test.")
                        || name.contains(".spec.")) return true;
        return name.equals("package-lock.json")
                        || name.equals("pnpm-lock.yaml")
                        || name.equals("yarn.lock")
                        || name.equals("bun.lockb")
                        || name.equals("contract.lock.json")
                        || name.endsWith(".lock");
    }
}
