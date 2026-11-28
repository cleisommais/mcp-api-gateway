package com.prreview.agent.service;

import com.prreview.common.json.Json;
import com.prreview.agent.provider.OllamaModelClient;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.port.ReviewModel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A zero-candidate review needs a second pass over the same complete pinned context. */
final class CleanReviewAuditor implements ReviewModel {
    static final String VERSION = "clean-review-audit-v3";
    private static final String INSTRUCTION =
            """

Perform an independent correctness audit before concluding this change has no findings.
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
        audit.put("status", "incomplete");
        audit.put("strategy", reducedAfterIncomplete ? "lower-thinking-after-prior-output-limit" : "configured");
        batches.add(audit);
        // Exceptions deliberately propagate: an uncompleted audit cannot produce a clean review.
        ModelGeneration second;
        try {
            second = (reducedAfterIncomplete ? retryModel : auditModel)
                    .generate(system + INSTRUCTION, context, schema);
        } catch (OllamaModelClient.IncompleteGeneration incomplete) {
            if (retryModel == null || reducedAfterIncomplete) throw incomplete;
            reducedAfterIncomplete = true;
            audit.put("retry", "lower-thinking-after-output-limit");
            second = retryModel.generate(system + INSTRUCTION, context, schema);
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
                        "Second correctness pass on zero-candidate batches; not a guarantee of no"
                                + " missed defects"));
    }
}
