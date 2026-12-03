package com.prreview.domain.model;

public record ModelGeneration(
        String content, long durationMillis, long promptTokens, long outputTokens, Long loadMillis) {
    public ModelGeneration(String content, long durationMillis, long promptTokens, long outputTokens) {
        this(content, durationMillis, promptTokens, outputTokens, null);
    }
}
