package com.prreview.agent.service;

import com.prreview.common.json.Json;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Bounded, immutable pinned evidence for verifying candidates outside a diff segment. */
final class CandidateContext {
    static final class ContextBudgetExceeded extends java.io.IOException {
        ContextBudgetExceeded() {
            super("Verifier context exceeds the conservative request budget");
        }
    }
    @FunctionalInterface interface Reader { String read(String path) throws Exception; }
    @FunctionalInterface interface Excerpter {
        com.prreview.domain.model.PinnedFileExcerpt read(String path, int line, int radius) throws Exception;
    }
    @FunctionalInterface interface LineProver {
        boolean check(String path, int line, int originalLine, String literal, String evidence) throws Exception;
    }
    @FunctionalInterface interface InputFits { boolean test(String input) throws Exception; }
    private final Reader reader;
    private final Excerpter excerpter;
    private final LineProver lineProver;
    private final List<String> contracts;
    private final Set<String> repositoryPaths;
    private final Map<String, String> cache = new HashMap<>();
    private final Set<String> excerptPaths = new HashSet<>();
    private final Set<Integer> unavailableCandidates = new HashSet<>();
    private final Map<Integer, String> unavailableReasons = new HashMap<>();
    CandidateContext(Reader reader) { this(reader, List.of(), List.of()); }
    CandidateContext(Reader reader, List<String> contracts) { this(reader, contracts, List.of()); }
    CandidateContext(Reader reader, List<String> contracts, List<String> repositoryPaths) {
        this(reader, null, contracts, repositoryPaths);
    }
    CandidateContext(Reader reader, Excerpter excerpter, List<String> contracts, List<String> repositoryPaths) {
        this(reader, excerpter, null, contracts, repositoryPaths);
    }
    CandidateContext(Reader reader, Excerpter excerpter, LineProver lineProver,
            List<String> contracts, List<String> repositoryPaths) {
        this.reader = reader;
        this.excerpter = excerpter;
        this.lineProver = lineProver;
        this.contracts = List.copyOf(contracts);
        this.repositoryPaths = Set.copyOf(repositoryPaths);
    }

    String input(String context, List<?> candidates, int budget) throws Exception {
        return input(context, candidates, budget, candidates);
    }

    String input(String context, List<?> candidates, int budget, List<?> retrievalHints) throws Exception {
        return input(context, candidates, budget, retrievalHints, input -> true);
    }

    String input(String context, List<?> candidates, int budget, List<?> retrievalHints,
            InputFits requestFits) throws Exception {
        InputFits fitsInput = input -> input.getBytes(StandardCharsets.UTF_8).length <= budget
                && requestFits.test(input);
        unavailableCandidates.clear();
        unavailableReasons.clear();
        if (candidates.size() > 20) throw new java.io.IOException("Too many candidates");
        var payload = new LinkedHashMap<String, Object>();
        payload.put("change", Json.object(context));
        payload.put("candidates", candidates);
        var heads = new LinkedHashMap<String, Object>();
        payload.put("pinnedHeadContext", heads);
        var relatedContext = new LinkedHashMap<String, Object>();
        payload.put("pinnedRelatedContext", relatedContext);
        var operations = new ArrayList<Object>();
        payload.put("pinnedContractOperations", operations);
        // Reserve both flags before selecting optional context; true is shorter than false.
        payload.put("contractContextIncomplete", false);
        payload.put("relatedContextIncomplete", false);
        if (!fits(payload, fitsInput)) throw new ContextBudgetExceeded();
        var hints = new StringBuilder();
        for (Object item : retrievalHints) {
            var finding = Json.map(item);
            hints.append(Json.text(finding, "evidence")).append(' ').append(Json.text(finding, "explanation")).append('\n');
        }
        for (String contract : contracts) {
            try {
                var document = Json.object(read(contract));
                var paths = Json.map(document.getOrDefault("paths", Map.of()));
                for (var path : paths.entrySet()) for (var method : Json.map(path.getValue()).entrySet()) {
                    if (!(method.getValue() instanceof Map<?, ?> operation)
                            || !(operation.get("operationId") instanceof String id) || id.isBlank()) continue;
                    if (!Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(id) + "(?![A-Za-z0-9_])").matcher(hints).find()) continue;
                    if (operations.size() >= 3) break;
                    var referenceContext = references(operation, document);
                    var entry = new LinkedHashMap<String, Object>();
                    entry.put("file", contract);
                    entry.put("path", path.getKey());
                    entry.put("method", method.getKey());
                    entry.put("operation", operation);
                    entry.put("resolvedReferences", referenceContext.references());
                    if (!referenceContext.complete()) payload.put("contractContextIncomplete", true);
                    operations.add(entry);
                    if (!fits(payload, fitsInput)) {
                        entry.remove("resolvedReferences");
                        payload.put("contractContextIncomplete", true);
                        if (!fits(payload, fitsInput)) operations.removeLast();
                    }
                }
            } catch (Exception unavailable) {
                payload.put("contractContextIncomplete", true);
            }
        }
        for (Object item : candidates) {
            var candidate = Json.map(item);
            String path = Json.text(candidate, "file");
            if (heads.containsKey(path)) continue;
            String content;
            try {
                content = read(path);
            } catch (Exception unavailable) {
                if (excerpter == null) throw unavailable;
                addExcerptContext(payload, heads, path, candidates, fitsInput);
                continue;
            }
            String[] lines = content.split("\n", -1);
            var positions = new TreeSet<Integer>();
            for (Object related : candidates) {
                var finding = Json.map(related);
                if (!path.equals(finding.get("file"))) continue;
                int index = ((Number) finding.get("line")).intValue() - 1;
                if (index < 0 || index >= lines.length || !lines[index].strip().equals(Json.text(finding, "evidence").strip()))
                    throw new java.io.IOException("Pinned head does not match candidate location");
                positions.add(index);
            }

            heads.put(path, Map.of("complete", true, "content", content));
            if (fits(payload, fitsInput)) continue;
            heads.remove(path);
            var symbols = new LinkedHashSet<String>();
            addRetrievalSymbols(symbols, retrievalHints, path);
            var evidence = new LinkedHashMap<String, Object>();
            var head = new LinkedHashMap<String, Object>();
            head.put("complete", false); head.put("symbols", evidence);
            head.put("scope", "Occurrence counts cover the entire pinned file; excerpts are partial and cannot establish absence of other definitions.");
            heads.put(path, head);
            boolean located = false;
            for (int radius : List.of(24, 12, 6, 2)) {
                head.put("locations", locations(lines, positions, radius));
                head.put("locationRadius", radius);
                if (fits(payload, fitsInput)) { located = true; break; }
            }
            if (!located) throw new ContextBudgetExceeded();
            for (String symbol : symbols) {
                var matches = new ArrayList<Integer>();
                var pattern = Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(symbol) + "(?![A-Za-z0-9_$])");
                for (int i = 0; i < lines.length; i++) if (pattern.matcher(lines[i]).find()) matches.add(i);
                var excerpts = new ArrayList<String>();
                var declaration = Pattern.compile("^\\s*(?:[\"']?" + Pattern.quote(symbol)
                        + "[\"']?\\s*[:=]|(?:export\\s+)?(?:async\\s+)?(?:function|const|let|class|interface|type)\\s+"
                        + Pattern.quote(symbol) + "\\b)");
                // References often precede a definition (OpenAPI components and hoisted helpers).
                // Prefer declarations over the first few uses, which cannot refute absence claims.
                var selected = matches.stream().sorted(Comparator
                        .comparingInt((Integer index) -> declaration.matcher(lines[index]).find() ? 0 : 1)
                        .thenComparingInt(Integer::intValue)).limit(4).toList();
                for (int index : selected) {
                    var text = new StringBuilder();
                    for (int i = Math.max(0, index - 3); i < Math.min(lines.length, index + 17); i++)
                        text.append(i + 1).append(": ").append(lines[i]).append('\n');
                    excerpts.add(text.toString());
                }
                evidence.put(symbol, Map.of("matchingLines", matches.size(), "excerpts", excerpts));
                if (!fits(payload, fitsInput)) evidence.remove(symbol);
            }
            if (!fits(payload, fitsInput)) throw new ContextBudgetExceeded();
        }
        if (!candidates.isEmpty() && unavailableCandidates.size() == candidates.size()
                && unavailableReasons.values().stream().allMatch("context-budget-exceeded"::equals))
            throw new ContextBudgetExceeded();
        if (!candidates.isEmpty() && unavailableCandidates.size() == candidates.size())
            throw new java.io.IOException("All candidate locations are unavailable");
        addImportedDeclarations(payload, relatedContext, candidates, retrievalHints, fitsInput);
        if (Boolean.FALSE.equals(payload.get("contractContextIncomplete")))
            payload.remove("contractContextIncomplete");
        if (Boolean.FALSE.equals(payload.get("relatedContextIncomplete")))
            payload.remove("relatedContextIncomplete");
        if (!fits(payload, fitsInput)) throw new ContextBudgetExceeded();
        return Json.write(payload);
    }

    private void addExcerptContext(Map<String, Object> payload, Map<String, Object> heads,
            String path, List<?> candidates, InputFits fitsInput) throws Exception {
        var related = new ArrayList<Integer>();
        for (int i = 0; i < candidates.size(); i++)
            if (path.equals(Json.map(candidates.get(i)).get("file"))) related.add(i);
        var head = new LinkedHashMap<String, Object>();
        head.put("complete", false);
        head.put("scope", "Partial excerpts only; absence or occurrence counts cannot be inferred. "
                + "unavailableCandidates lists candidate indexes without verified location context.");
        var missing = new ArrayList<>(related);
        head.put("unavailableCandidates", missing);
        var locations = new ArrayList<String>();
        head.put("locations", locations);
        heads.put(path, head);
        payload.put("relatedContextIncomplete", true);
        excerptPaths.add(path);
        if (!fits(payload, fitsInput)) throw new ContextBudgetExceeded();
        for (int index : related) {
            var candidate = Json.map(candidates.get(index));
            int line = ((Number) candidate.get("line")).intValue();
            boolean available = false;
            String reason = "context-budget-exceeded";
            for (int radius : List.of(2, 0)) {
                try {
                    var excerpt = excerpter.read(path, line, radius);
                    var actual = excerpt.lines().stream().filter(entry -> entry.number() == line).toList();
                    if (actual.size() != 1
                            || !actual.getFirst().text().strip().equals(Json.text(candidate, "evidence").strip())) {
                        reason = "pinned-location-mismatch";
                        break;
                    }
                    var text = new StringBuilder();
                    for (var entry : excerpt.lines())
                        text.append(entry.number()).append(": ").append(entry.text()).append('\n');
                    locations.add(text.toString());
                    missing.remove(Integer.valueOf(index));
                    if (fits(payload, fitsInput)) {
                        available = true;
                        break;
                    }
                    locations.removeLast();
                    missing.add(index);
                    reason = "context-budget-exceeded";
                } catch (Exception unavailable) {
                    reason = unavailable.getClass().getSimpleName();
                }
            }
            if (!available) {
                unavailableCandidates.add(index);
                unavailableReasons.put(index, reason);
            }
        }
    }

    boolean usesExcerpt(String path) { return excerptPaths.contains(path); }
    boolean canProveLine() { return lineProver != null; }
    boolean unavailableCandidate(int index) { return unavailableCandidates.contains(index); }
    String unavailableReason(int index) { return unavailableReasons.get(index); }
    List<Integer> unavailableCandidateIndices() { return unavailableCandidates.stream().sorted().toList(); }

    boolean verifyOccurrences(
            Map<String, Object> candidate, List<?> occurrences, Map<String, Object> payload)
            throws Exception {
        if (occurrences.size() != 2) return false;
        var first = location(occurrences.get(0), payload);
        var second = location(occurrences.get(1), payload);
        if (first == null || second == null
                || !first.path().equals(candidate.get("file"))
                || !first.path().equals(second.path())
                || first.line() == second.line()
                || first.column() != 1 || second.column() != 1
                || !first.text().equals(first.fullLine())
                || !second.text().equals(second.fullLine())
                || !first.text().trim().equals(second.text().trim()))
            return false;
        int candidateLine = ((Number) candidate.get("line")).intValue();
        String evidence = Json.text(candidate, "evidence");
        return (first.line() == candidateLine && first.text().equals(evidence))
                || (second.line() == candidateLine && second.text().equals(evidence));
    }

    boolean hasUniqueExactLine(String path, int line, int originalLine, String evidence) throws Exception {
        return hasUniqueExactLine(path, line, originalLine, evidence, evidence);
    }

    boolean hasUniqueExactLine(String path, int line, int originalLine, String literal, String evidence)
            throws Exception {
        if (literal == null || evidence == null || evidence.isBlank()
                || !literal.strip().equals(evidence.strip())) return false;
        if (lineProver != null)
            return lineProver.check(path, line, originalLine, literal, evidence);
        String content;
        try {
            content = read(path);
        } catch (Exception unavailable) {
            if (lineProver == null) throw unavailable;
            return lineProver.check(path, line, originalLine, literal, evidence);
        }
        String[] lines = content.split("\n", -1);
        if (line < 1 || line > lines.length) return false;
        if (originalLine >= 1 && originalLine <= lines.length) {
            String original = lines[originalLine - 1];
            if (original.endsWith("\r")) original = original.substring(0, original.length() - 1);
            if (lineProver == null
                    ? !original.equals(evidence) && original.contains(evidence)
                    : !original.strip().equals(evidence.strip()) && original.contains(evidence.strip()))
                return false;
        }
        int matches = 0;
        boolean atLine = false;
        for (int i = 0; i < lines.length; i++) {
            String actual = lines[i];
            if (actual.endsWith("\r")) actual = actual.substring(0, actual.length() - 1);
            if (lineProver == null ? actual.equals(evidence)
                    : actual.strip().equals(evidence.strip())) {
                matches++;
                if (i == line - 1 && actual.equals(literal)) atLine = true;
                if (matches > 1) return false;
            }
        }
        return atLine && matches == 1;
    }

    boolean verifyRuntimeEvidence(List<?> evidence, Map<String, Object> payload) throws Exception {
        if (evidence.isEmpty() || evidence.size() > 2) return false;
        for (Object value : evidence) if (location(value, payload) == null) return false;
        return true;
    }

    private record Location(String path, int line, int column, String text, String fullLine) {}

    private Location location(Object value, Map<String, Object> payload) throws Exception {
        if (!(value instanceof Map<?, ?>)) return null;
        var location = Json.map(value);
        if (!location.keySet().equals(Set.of("file", "line", "column", "text"))
                || !(location.get("file") instanceof String path)
                || !(location.get("text") instanceof String text) || text.isBlank()
                || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0
                || !(location.get("line") instanceof Integer || location.get("line") instanceof Long)
                || !(location.get("column") instanceof Integer || location.get("column") instanceof Long))
            return null;
        long line = ((Number) location.get("line")).longValue();
        long column = ((Number) location.get("column")).longValue();
        if (line < 1 || line > Integer.MAX_VALUE || column < 1 || column > Integer.MAX_VALUE)
            return null;
        var heads = Json.map(payload.getOrDefault("pinnedHeadContext", Map.of()));
        var related = Json.map(payload.getOrDefault("pinnedRelatedContext", Map.of()));
        Object rawContext = heads.containsKey(path) ? heads.get(path) : related.get(path);
        if (!(rawContext instanceof Map<?, ?>)) return null;
        var visible = Json.map(rawContext);
        String rawLine;
        if (excerptPaths.contains(path)) {
            var fetched = excerpter.read(path, (int) line, 0).lines().stream()
                    .filter(entry -> entry.number() == line).toList();
            if (fetched.size() != 1) return null;
            rawLine = fetched.getFirst().text();
        } else {
            String[] lines = read(path).split("\n", -1);
            if (line > lines.length) return null;
            rawLine = lines[(int) line - 1];
        }
        String actual = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
        if (column - 1 > actual.length() || !actual.startsWith(text, (int) column - 1))
            return null;
        if (!Boolean.TRUE.equals(visible.get("complete"))
                && !visibleLine(visible, (int) line, rawLine)) return null;
        return new Location(path, (int) line, (int) column, text, actual);
    }

    private static boolean visibleLine(Map<String, Object> context, int line, String actual) {
        String expected = line + ": " + actual;
        var excerpts = new ArrayList<Object>();
        excerpts.addAll(Json.list(context.getOrDefault("locations", List.of())));
        excerpts.addAll(Json.list(context.getOrDefault("declarations", List.of())));
        for (Object symbol : Json.map(context.getOrDefault("symbols", Map.of())).values())
            excerpts.addAll(Json.list(Json.map(symbol).getOrDefault("excerpts", List.of())));
        for (Object excerpt : excerpts) {
            if (!(excerpt instanceof String text)) continue;
            for (String visible : text.split("\n", -1)) if (visible.equals(expected)) return true;
        }
        return false;
    }

    private void addImportedDeclarations(
            Map<String, Object> payload,
            Map<String, Object> related,
            List<?> candidates,
            List<?> retrievalHints,
            InputFits fitsInput) throws Exception {
        var candidatePaths = new HashSet<String>();
        for (Object value : candidates) candidatePaths.add(Json.text(Json.map(value), "file"));
        var hints = new StringBuilder();
        for (Object value : retrievalHints) {
            var finding = Json.map(value);
            hints.append(Json.text(finding, "evidence")).append(' ')
                    .append(Json.text(finding, "explanation")).append('\n');
        }
        var attempted = new HashSet<String>();
        var importPattern = Pattern.compile(
                "(?m)^\\s*import\\s+([\\s\\S]{1,300}?)\\s+from\\s*['\"]([^'\"]+)['\"]");
        for (Object value : candidates) {
            String sourcePath = Json.text(Json.map(value), "file");
            if (excerptPaths.contains(sourcePath)) {
                payload.put("relatedContextIncomplete", true);
                continue;
            }
            String source = read(sourcePath);
            var symbols = new LinkedHashSet<String>();
            addRetrievalSymbols(symbols, retrievalHints, sourcePath);
            if (symbols.isEmpty()) continue;
            var matcher = importPattern.matcher(source);
            while (matcher.find()) {
                String clause = matcher.group(1);
                String specifier = matcher.group(2);
                if (!importsRelevant(clause, symbols, hints)) continue;
                if (!specifier.startsWith(".") || related.size() >= 6) {
                    payload.put("relatedContextIncomplete", true);
                    continue;
                }
                String importedPath = resolveChangedImport(sourcePath, specifier);
                if (importedPath == null) {
                    payload.put("relatedContextIncomplete", true);
                    continue;
                }
                if (candidatePaths.contains(importedPath) || !attempted.add(importedPath)) continue;
                String content = read(importedPath);
                var excerpts = declarations(content, symbols);
                if (excerpts.isEmpty()) {
                    payload.put("relatedContextIncomplete", true);
                    continue;
                }
                related.put(importedPath, Map.of("complete", false, "declarations", excerpts));
                if (!fits(payload, fitsInput)) {
                    related.remove(importedPath);
                    payload.put("relatedContextIncomplete", true);
                }
            }
        }
    }

    private String resolveChangedImport(String sourcePath, String specifier) {
        try {
            var parent = java.nio.file.Path.of(sourcePath).getParent();
            if (parent == null) return null;
            String base = parent.resolve(specifier).normalize().toString().replace('\\', '/');
            if (base.equals("..") || base.startsWith("../")) return null;
            var candidates = new ArrayList<String>();
            candidates.add(base);
            if (!base.matches(".*\\.[A-Za-z0-9]+$")) {
                for (String extension : List.of(".ts", ".tsx", ".js", ".jsx", ".mjs", ".cjs"))
                    candidates.add(base + extension);
                for (String index : List.of("/index.ts", "/index.tsx", "/index.js", "/index.jsx"))
                    candidates.add(base + index);
            }
            return candidates.stream().filter(repositoryPaths::contains).findFirst().orElse(null);
        } catch (RuntimeException invalidPath) {
            return null;
        }
    }

    private static boolean importsRelevant(String clause, Set<String> symbols, StringBuilder hints) {
        var names = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*").matcher(clause);
        while (names.find()) {
            String name = names.group();
            if (symbols.contains(name)
                    && Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(name)
                            + "(?![A-Za-z0-9_$])").matcher(hints).find()) return true;
        }
        return false;
    }

    private static List<String> declarations(String content, Set<String> symbols) {
        String[] lines = content.split("\n", -1);
        var excerpts = new ArrayList<String>();
        for (String symbol : symbols) {
            var declaration = Pattern.compile(
                    "^\\s*(?:export\\s+)?(?:declare\\s+)?(?:abstract\\s+)?(?:async\\s+)?"
                            + "(?:function|const|let|var|class|interface|type|enum)\\s+"
                            + Pattern.quote(symbol) + "\\b");
            for (int index = 0; index < lines.length && excerpts.size() < 8; index++) {
                if (!declaration.matcher(lines[index]).find()) continue;
                var text = new StringBuilder();
                for (int i = Math.max(0, index - 2); i < Math.min(lines.length, index + 18); i++)
                    text.append(i + 1).append(": ").append(lines[i]).append('\n');
                excerpts.add(text.toString());
                break;
            }
            if (excerpts.size() >= 8) break;
        }
        return excerpts;
    }

    private static void addRetrievalSymbols(
            Set<String> symbols, List<?> retrievalHints, String path) {
        for (Object value : retrievalHints) {
            var finding = Json.map(value);
            if (!path.equals(finding.get("file"))) continue;
            for (String field : List.of("evidence", "explanation")) {
                var names = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]{3,}")
                        .matcher(Json.text(finding, field));
                while (names.find() && symbols.size() < 24) symbols.add(names.group());
            }
        }
    }

    private record ReferenceContext(List<Object> references, boolean complete) {}

    private static ReferenceContext references(Object operation, Map<String, Object> document) {
        var found = new ArrayList<Object>();
        var visited = new HashSet<String>();
        boolean complete = collectReferences(operation, document, visited, found, 0);
        return new ReferenceContext(List.copyOf(found), complete);
    }

    private static boolean collectReferences(
            Object value, Map<String, Object> document, Set<String> visited, List<Object> found, int depth) {
        if (depth > 12 || found.size() >= 16) return false;
        boolean complete = true;
        if (value instanceof Map<?, ?> map) {
            Object rawReference = map.get("$ref");
            if (rawReference instanceof String reference && visited.add(reference)) {
                Object definition = resolveReference(document, reference);
                if (definition == null) complete = false;
                else {
                    found.add(Map.of("ref", reference, "definition", definition));
                    complete &= collectReferences(definition, document, visited, found, depth + 1);
                }
            }
            for (var entry : map.entrySet()) {
                if (!"$ref".equals(entry.getKey()))
                    complete &= collectReferences(entry.getValue(), document, visited, found, depth + 1);
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list)
                complete &= collectReferences(item, document, visited, found, depth + 1);
        }
        return complete;
    }

    private static Object resolveReference(Map<String, Object> document, String reference) {
        if (!reference.startsWith("#/components/")) return null;
        Object current = document;
        for (String segment : reference.substring(2).split("/")) {
            String key = segment.replace("~1", "/").replace("~0", "~");
            if (!(current instanceof Map<?, ?> map) || !map.containsKey(key)) return null;
            current = map.get(key);
        }
        return current;
    }

    private static List<String> locations(String[] lines, SortedSet<Integer> positions, int radius) {
        var ranges = new ArrayList<int[]>();
        for (int index : positions) {
            int start = Math.max(0, index - radius), end = Math.min(lines.length, index + radius + 1);
            if (!ranges.isEmpty() && start <= ranges.getLast()[1]) ranges.getLast()[1] = Math.max(ranges.getLast()[1], end);
            else ranges.add(new int[] {start, end});
        }
        var result = new ArrayList<String>();
        for (var range : ranges) {
            var text = new StringBuilder();
            for (int i = range[0]; i < range[1]; i++) text.append(i + 1).append(": ").append(lines[i]).append('\n');
            result.add(text.toString());
        }
        return result;
    }

    private String read(String path) throws Exception {
        String content = cache.get(path);
        if (content == null) { content = reader.read(path); cache.put(path, content); }
        return content;
    }

    private static boolean fits(Object value, InputFits fitsInput) throws Exception {
        return fitsInput.test(Json.write(value));
    }
}
