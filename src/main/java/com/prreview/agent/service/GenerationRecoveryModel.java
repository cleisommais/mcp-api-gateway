package com.prreview.agent.service;

import com.prreview.domain.port.ReviewModel;
import com.prreview.domain.model.ModelGeneration;
import java.util.Map;

/** One incomplete-generation recovery, sharing the session limiter and reserving its full request. */
final class GenerationRecoveryModel implements ReviewModel.Delegating {
    private final ReviewModel first, recovery;
    GenerationRecoveryModel(ReviewModel first, ReviewModel recovery) { this.first = first; this.recovery = recovery; }
    public String name() { return first.name(); }
    public ReviewModel delegate() { return first; }
    public InputBudget inputBudget(String system, String input, Map<String, Object> schema) throws Exception {
        return first.inputBudget(system, input, schema);
    }
    public ModelGeneration generate(String system, String input, Map<String, Object> schema) throws Exception {
        try { return first.generate(system, input, schema); }
        catch (ReviewModel.IncompleteGeneration incomplete) {
            var budget = recovery.inputBudget(system, input, schema);
            if (budget != null && !budget.fits()) throw new ReviewModel.RequestTooLarge();
            return recovery.generate(system, input, schema);
        }
    }
}
