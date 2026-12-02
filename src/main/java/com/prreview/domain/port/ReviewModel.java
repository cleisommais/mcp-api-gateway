package com.prreview.domain.port;

import com.prreview.domain.model.ModelGeneration;

import java.util.Map;

public interface ReviewModel {
    final class RequestTooLarge extends java.io.IOException {
        public RequestTooLarge() { super("Model request exceeds the conservative context budget; request not sent"); }
    }
    class IncompleteGeneration extends java.io.IOException {
        public IncompleteGeneration(String message) { super(message); }
    }
    record InputBudget(int contextTokens, int outputTokens, int marginTokens, long requestBytes) {
        public boolean fits() {
            return contextTokens > 0 && outputTokens >= 0 && marginTokens >= 0 && requestBytes >= 0
                    && requestBytes <= (long) contextTokens - outputTokens - marginTokens;
        }
        public long remaining() { return (long) contextTokens - outputTokens - marginTokens - requestBytes; }
    }

    static InputBudget restrictive(InputBudget first, InputBudget second) {
        if (first == null) return second;
        if (second == null) return first;
        return first.remaining() <= second.remaining() ? first : second;
    }

    /** Conservative transport-byte budget, or null when the implementation has no such profile. */
    default InputBudget inputBudget(String system, String context, Map<String, Object> schema)
            throws Exception {
        return null;
    }

    ModelGeneration generate(String system, String context, Map<String, Object> schema)
            throws Exception;

    String name();
}
