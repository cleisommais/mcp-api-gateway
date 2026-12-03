package com.prreview.domain.port;

import com.prreview.domain.model.ModelGeneration;

import java.util.Map;

public interface ReviewModel {
    /** Marker for offline replay adapters whose frozen candidate identities are trusted. */
    interface TrustedCandidateIdentities extends ReviewModel {
        @Override
        default boolean preservesCandidateIdentities() {
            return true;
        }
    }

    default boolean preservesCandidateIdentities() {
        return false;
    }

    interface Delegating extends ReviewModel {
        ReviewModel delegate();

        @Override
        default boolean preservesCandidateIdentities() {
            return delegate().preservesCandidateIdentities();
        }

        @Override
        default java.util.List<java.util.Map<String, Object>> outstandingCandidates() {
            return delegate().outstandingCandidates();
        }
    }

    final class RequestTooLarge extends java.io.IOException {
        public final String providerMessage;
        public final Long requestedTokens;
        public final Long availableTokens;

        public RequestTooLarge() {
            this("Model request exceeds the conservative context budget; request not sent", null, null, null);
        }

        public RequestTooLarge(String message) {
            this(message, null, null, null);
        }

        public RequestTooLarge(
                String message, String providerMessage, Long requestedTokens, Long availableTokens) {
            super(message);
            this.providerMessage = providerMessage;
            this.requestedTokens = requestedTokens;
            this.availableTokens = availableTokens;
        }
    }
    class IncompleteGeneration extends java.io.IOException {
        public IncompleteGeneration(String message) { super(message); }
    }
    record InputBudget(int contextTokens, int outputTokens, int marginTokens, long requestBytes,
                       long transportBytes) {
        public InputBudget(int contextTokens, int outputTokens, int marginTokens, long requestBytes) {
            this(contextTokens, outputTokens, marginTokens, requestBytes, 0);
        }
        public boolean fits() {
            return contextTokens > 0 && outputTokens >= 0 && marginTokens >= 0 && requestBytes >= 0
                    && transportBytes >= 0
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

    /** Frozen replay candidates that no routed batch can truthfully own. */
    default java.util.List<java.util.Map<String, Object>> outstandingCandidates() {
        return java.util.List.of();
    }

    ModelGeneration generate(String system, String context, Map<String, Object> schema)
            throws Exception;

    String name();
}
