package com.prreview.domain.model;

import java.util.List;

/**
 * Bounded snippets from integrity-checked blobs of the pinned head tree. A search aid for locating
 * callers, definitions, contracts and tests; never a complete tree or file.
 */
public record PinnedTreeMatches(
        String sha, List<String> literals, List<Snippet> snippets, boolean truncated,
        boolean complete, int filesSearched, SearchScope scope) {
    public PinnedTreeMatches {
        // Older MCP servers omit the additive scope field. Their snippets remain usable, not absence proofs.
        if (scope == null) { scope = new SearchScope(false, 0, List.of(), true); complete = false; }
    }
    /** Additive search diagnostics; legacy complete is conservatively repository-wide. */
    public record Exclusion(String file, String reason) {}
    public record SearchScope(boolean indexedScopeComplete, int excludedFileCount,
            List<Exclusion> excludedFiles, boolean exclusionsTruncated) {}
    public PinnedTreeMatches(String sha, List<String> literals, List<Snippet> snippets, boolean truncated,
            boolean complete, int filesSearched) {
        this(sha, literals, snippets, truncated, complete, filesSearched,
                new SearchScope(complete, 0, List.of(), false));
    }
    public static final int MAX_SNIPPETS = 12;
    public static final int MAX_PER_FILE = 3;
    public static final int CONTEXT_LINES = 2;
    public static final int MAX_LINE_LENGTH = 2_000;

    /** Lines around one match; {@code line} is the matching line number. */
    public record Snippet(String path, int line, List<PinnedFileExcerpt.Line> lines) {}

    public PinnedTreeMatches checked(String expectedSha, List<String> expectedLiterals)
            throws java.io.IOException {
        if (!expectedSha.equals(sha) || !expectedLiterals.equals(literals) || snippets == null
                || snippets.size() > MAX_SNIPPETS || filesSearched < 0)
            throw new java.io.IOException("Invalid tree search identity");
        if (scope == null || scope.excludedFileCount() < 0 || scope.excludedFiles() == null
                || scope.excludedFiles().size() > 100 || scope.excludedFiles().size() > scope.excludedFileCount()
                || (!scope.exclusionsTruncated() && scope.excludedFiles().size() != scope.excludedFileCount())
                || (complete && (!scope.indexedScopeComplete() || scope.excludedFileCount() != 0 || scope.exclusionsTruncated())))
            throw new java.io.IOException("Invalid search completeness scope");
        for (var excluded : scope.excludedFiles()) {
            if (excluded == null || excluded.file() == null || excluded.file().isBlank()
                    || excluded.file().startsWith("/") || excluded.file().contains("\\")
                    || excluded.file().indexOf('\0') >= 0 || excluded.reason() == null || excluded.reason().isBlank())
                throw new java.io.IOException("Invalid excluded file scope");
            for (String part : excluded.file().split("/", -1))
                if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new java.io.IOException("Invalid excluded path");
        }
        for (var snippet : snippets) {
            if (snippet == null || snippet.path() == null || snippet.path().isBlank()
                    || snippet.path().startsWith("/") || snippet.path().contains("\\")
                    || snippet.path().indexOf('\0') >= 0 || snippet.lines() == null
                    || snippet.lines().isEmpty() || snippet.lines().size() > 2 * CONTEXT_LINES + 1)
                throw new java.io.IOException("Invalid tree search snippet");
            for (String part : snippet.path().split("/", -1))
                if (part.isEmpty() || part.equals(".") || part.equals(".."))
                    throw new java.io.IOException("Invalid tree search snippet");
            int previous = 0;
            boolean matched = false;
            for (var entry : snippet.lines()) {
                if (entry == null || entry.number() <= previous || entry.text() == null
                        || Math.abs(entry.number() - snippet.line()) > CONTEXT_LINES
                        || entry.text().length() > MAX_LINE_LENGTH || entry.text().indexOf('\n') >= 0
                        || entry.text().indexOf('\0') >= 0)
                    throw new java.io.IOException("Invalid tree search lines");
                if (entry.number() == snippet.line() && literals.stream().anyMatch(entry.text()::contains))
                    matched = true;
                previous = entry.number();
            }
            if (!matched) throw new java.io.IOException("Invalid tree search match");
        }
        String text = com.prreview.common.json.Json.write(this);
        String envelope = com.prreview.common.json.Json.write(java.util.Map.of(
                "structuredContent", this,
                "content", List.of(java.util.Map.of("type", "text", "text", text))));
        if (envelope.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 127_000)
            throw new java.io.IOException("Tree search response exceeds byte limit");
        return this;
    }

    /** Shared, deterministic search over already verified file lines. */
    public static PinnedTreeMatches search(
            String sha, List<String> literals, java.util.SortedMap<String, List<String>> files,
            boolean complete) throws java.io.IOException {
        return search(sha, literals, files, complete, new SearchScope(complete, 0, List.of(), false));
    }

    public static PinnedTreeMatches search(String sha, List<String> literals,
            java.util.SortedMap<String, List<String>> files, boolean complete, SearchScope scope) throws java.io.IOException {
        PinnedLineMatches.validateLiterals(literals);
        var declaration = java.util.regex.Pattern.compile(
                "^\\s*(?:export\\s+)?(?:default\\s+)?(?:declare\\s+)?(?:abstract\\s+)?(?:async\\s+)?"
                        + "(?:function|class|interface|type|enum|const|let|var|def|public|private|protected|static)\\b");
        record Hit(String path, int line, boolean declaration) {}
        var hits = new java.util.ArrayList<Hit>();
        boolean truncated = false;
        for (var file : files.entrySet()) {
            int perFile = 0;
            var lines = file.getValue();
            for (int i = 0; i < lines.size(); i++) {
                String text = lines.get(i);
                if (literals.stream().noneMatch(text::contains)) continue;
                if (text.length() > MAX_LINE_LENGTH || perFile >= MAX_PER_FILE) {
                    truncated = true;
                    continue;
                }
                hits.add(new Hit(file.getKey(), i + 1, declaration.matcher(text).find()));
                perFile++;
            }
        }
        hits.sort(java.util.Comparator.comparing((Hit hit) -> !hit.declaration()));
        if (hits.size() > MAX_SNIPPETS) truncated = true;
        var snippets = new java.util.ArrayList<Snippet>();
        for (var hit : hits.subList(0, Math.min(hits.size(), MAX_SNIPPETS))) {
            var lines = files.get(hit.path());
            var shown = new java.util.ArrayList<PinnedFileExcerpt.Line>();
            for (int number = Math.max(1, hit.line() - CONTEXT_LINES);
                    number <= Math.min(lines.size(), hit.line() + CONTEXT_LINES); number++)
                if (lines.get(number - 1).length() <= MAX_LINE_LENGTH)
                    shown.add(new PinnedFileExcerpt.Line(number, lines.get(number - 1)));
            snippets.add(new Snippet(hit.path(), hit.line(), List.copyOf(shown)));
        }
        var result = new PinnedTreeMatches(sha, List.copyOf(literals), List.copyOf(snippets), truncated,
                complete, files.size(), scope);
        // An oversized response is reduced rather than failed: fewer snippets, flagged as truncated.
        while (true) {
            try {
                return result.checked(sha, literals);
            } catch (java.io.IOException oversized) {
                if (result.snippets().size() <= 1) throw oversized;
                result = new PinnedTreeMatches(sha, result.literals(),
                        result.snippets().subList(0, result.snippets().size() / 2), true, complete, files.size(), scope);
            }
        }
    }

    public static boolean searchable(String path) {
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        return !lower.matches(".*\\.(png|jpe?g|gif|webp|ico|bmp|svgz|woff2?|ttf|eot|otf|pdf|zip|gz|tgz|jar|class|lock|map|min\\.js|min\\.css)$")
                && !lower.endsWith("package-lock.json") && !lower.contains("/generated/")
                && !lower.startsWith("node_modules/") && !lower.contains("/node_modules/");
    }
}
