package com.prreview.agent.service;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.port.ReviewModel;
import java.util.*;

/** One bounded retry for malformed JSON; never repairs or invents code findings. */
final class JsonRetryModel implements ReviewModel.Delegating {
    private static final String RETRY_INSTRUCTION =
            "\nThe previous response was not a valid JSON object. Return only valid JSON matching the schema. Close every array and object, and escape quotes inside strings. No markdown or extra text.";
    private final ReviewModel delegate;
    private final String role;
    private final List<Map<String, Object>> retries;
    JsonRetryModel(ReviewModel delegate, String role, List<Map<String, Object>> retries) {
        this.delegate = delegate; this.role = role; this.retries = retries;
    }
    @Override public String name() { return delegate.name(); }
    @Override public ReviewModel delegate() { return delegate; }
    @Override public InputBudget inputBudget(String system, String input, Map<String, Object> schema)
            throws Exception {
        return delegate.inputBudget(system + RETRY_INSTRUCTION, input, schema);
    }
    @Override public ModelGeneration generate(String system, String input, Map<String, Object> schema) throws Exception {
        var first = delegate.generate(system, input, schema);
        try { Json.object(first.content()); return first; }
        catch (java.io.IOException invalid) {
            var record = new LinkedHashMap<String, Object>();
            record.put("role", role); record.put("reason", "malformed-json"); record.put("status", "incomplete");
            retries.add(record);
            var second = delegate.generate(system + RETRY_INSTRUCTION, input, schema);
            record.put("status", "failed");
            Json.object(second.content());
            record.put("status", "recovered");
            return new ModelGeneration(second.content(), first.durationMillis() + second.durationMillis(),
                    first.promptTokens() + second.promptTokens(), first.outputTokens() + second.outputTokens());
        }
    }
}
