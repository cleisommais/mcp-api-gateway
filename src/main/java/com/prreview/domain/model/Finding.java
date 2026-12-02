package com.prreview.domain.model;

public record Finding(
        String file,
        int line,
        String severity,
        String explanation,
        String evidence,
        String evidenceSide,
        String baseSha) {
    public Finding(String file, int line, String severity, String explanation, String evidence) {
        this(file, line, severity, explanation, evidence, "head", null);
    }
}
