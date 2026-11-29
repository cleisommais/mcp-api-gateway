package com.prreview.domain.model;

import java.util.List;

/** Lines from a fully integrity-checked blob; the returned excerpt is not a complete file. */
public record PinnedFileExcerpt(String sha, String path, String blobSha, List<Line> lines) {
    public record Line(int number, String text) {}

    public PinnedFileExcerpt checked(String expectedSha, String expectedPath, int line, int radius)
            throws java.io.IOException {
        if (!expectedSha.equals(sha) || !expectedPath.equals(path) || blobSha == null
                || !blobSha.matches("[a-f0-9]{40}") || lines == null || lines.size() > 49)
            throw new java.io.IOException("Invalid excerpt identity");
        int previous = 0;
        for (var entry : lines) {
            if (entry == null || entry.number() <= previous
                    || Math.abs((long) line - entry.number()) > radius || entry.text() == null
                    || entry.text().length() > 128_000 || entry.text().indexOf('\n') >= 0
                    || entry.text().indexOf('\0') >= 0)
                throw new java.io.IOException("Invalid excerpt lines");
            previous = entry.number();
        }
        String text = com.prreview.common.json.Json.write(this);
        String envelope = com.prreview.common.json.Json.write(java.util.Map.of(
                "structuredContent", this,
                "content", List.of(java.util.Map.of("type", "text", "text", text))));
        if (envelope.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 127_000)
            throw new java.io.IOException("Excerpt response exceeds byte limit");
        return this;
    }
}
