package com.prreview.domain.model;

/** Result of a complete integrity-checked scan, not file or excerpt content. */
public record PinnedLineProof(
        String sha, String path, String blobSha, int line, int originalLine, boolean unique) {
    public PinnedLineProof checked(String expectedSha, String expectedPath, int expectedLine,
            int expectedOriginalLine) throws java.io.IOException {
        if (!expectedSha.equals(sha) || !expectedPath.equals(path)
                || blobSha == null || !blobSha.matches("[a-f0-9]{40}")
                || line != expectedLine || originalLine != expectedOriginalLine)
            throw new java.io.IOException("Invalid pinned line proof identity");
        String text = com.prreview.common.json.Json.write(this);
        String envelope = com.prreview.common.json.Json.write(java.util.Map.of(
                "structuredContent", this,
                "content", java.util.List.of(java.util.Map.of("type", "text", "text", text))));
        if (envelope.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 127_000)
            throw new java.io.IOException("Line proof response exceeds byte limit");
        return this;
    }
}
