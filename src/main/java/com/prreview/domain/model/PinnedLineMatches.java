package com.prreview.domain.model;

import java.util.List;

/** Lines of a fully integrity-checked blob that contain a requested literal; never the whole file. */
public record PinnedLineMatches(
        String sha, String path, String blobSha, List<String> literals,
        List<PinnedFileExcerpt.Line> lines, boolean truncated) {
    public static final int MAX_LITERALS = 8;
    public static final int MAX_MATCHES = 32;

    public static List<String> literals(Object value) {
        if (!(value instanceof List<?> list) || list.stream().anyMatch(item -> !(item instanceof String)))
            throw new IllegalArgumentException("Invalid line search literals");
        var result = list.stream().map(String.class::cast).toList();
        validateLiterals(result);
        return result;
    }

    public static void validateLiterals(List<String> literals) {
        if (literals == null || literals.isEmpty() || literals.size() > MAX_LITERALS
                || literals.stream().distinct().count() != literals.size())
            throw new IllegalArgumentException("Invalid line search literals");
        for (String literal : literals)
            if (literal == null || literal.length() < 3 || literal.length() > 200
                    || literal.isBlank() || literal.indexOf('\n') >= 0 || literal.indexOf('\r') >= 0
                    || literal.indexOf('\0') >= 0)
                throw new IllegalArgumentException("Invalid line search literal");
    }

    public PinnedLineMatches checked(String expectedSha, String expectedPath, List<String> expectedLiterals)
            throws java.io.IOException {
        if (!expectedSha.equals(sha) || !expectedPath.equals(path) || blobSha == null
                || !blobSha.matches("[a-f0-9]{40}") || !expectedLiterals.equals(literals)
                || lines == null || lines.size() > MAX_MATCHES)
            throw new java.io.IOException("Invalid line search identity");
        int previous = 0;
        for (var entry : lines) {
            if (entry == null || entry.number() <= previous || entry.text() == null
                    || entry.text().length() > 16_000 || entry.text().indexOf('\n') >= 0
                    || entry.text().indexOf('\0') >= 0
                    || literals.stream().noneMatch(entry.text()::contains))
                throw new java.io.IOException("Invalid line search matches");
            previous = entry.number();
        }
        String text = com.prreview.common.json.Json.write(this);
        String envelope = com.prreview.common.json.Json.write(java.util.Map.of(
                "structuredContent", this,
                "content", List.of(java.util.Map.of("type", "text", "text", text))));
        if (envelope.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 127_000)
            throw new java.io.IOException("Line search response exceeds byte limit");
        return this;
    }
}
