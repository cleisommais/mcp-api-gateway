package com.prreview.agent.service;

import com.prreview.common.json.Json;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Bounded, immutable same-file evidence for verifying claims outside a diff segment. */
final class CandidateContext {
    @FunctionalInterface interface Reader { String read(String path) throws Exception; }
    private final Reader reader;
    private final List<String> contracts;
    private final Map<String, String> cache = new HashMap<>();
    CandidateContext(Reader reader) { this(reader, List.of()); }
    CandidateContext(Reader reader, List<String> contracts) { this.reader = reader; this.contracts = List.copyOf(contracts); }

    String input(String context, List<?> candidates, int budget) throws Exception {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("change", Json.object(context));
        payload.put("candidates", candidates);
        var heads = new LinkedHashMap<String, Object>();
        payload.put("pinnedHeadContext", heads);
        var operations = new ArrayList<Object>();
        payload.put("pinnedContractOperations", operations);
        var hints = new StringBuilder();
        for (Object item : candidates) {
            var finding = Json.map(item);
            hints.append(Json.text(finding, "evidence")).append(' ').append(Json.text(finding, "explanation")).append('\n');
        }
        for (String contract : contracts) {
            try {
                var paths = Json.map(Json.object(read(contract)).getOrDefault("paths", Map.of()));
                for (var path : paths.entrySet()) for (var method : Json.map(path.getValue()).entrySet()) {
                    if (!(method.getValue() instanceof Map<?, ?> operation)
                            || !(operation.get("operationId") instanceof String id) || id.isBlank()) continue;
                    if (!Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(id) + "(?![A-Za-z0-9_])").matcher(hints).find()) continue;
                    if (operations.size() >= 3) break;
                    var entry = Map.of("file", contract, "path", path.getKey(), "method", method.getKey(), "operation", operation);
                    operations.add(entry);
                    if (!fits(payload, budget)) operations.removeLast();
                }
            } catch (Exception unavailable) {
                payload.put("contractContextIncomplete", true);
            }
        }
        for (Object item : candidates) {
            var candidate = Json.map(item);
            String path = Json.text(candidate, "file");
            if (heads.containsKey(path)) continue;
            String content = read(path);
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
            if (fits(payload, budget)) continue;
            heads.remove(path);
            var symbols = new LinkedHashSet<String>();
            for (Object related : candidates) {
                var finding = Json.map(related);
                if (!path.equals(finding.get("file"))) continue;
                var evidence = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]{3,}").matcher(Json.text(finding, "evidence"));
                while (evidence.find() && symbols.size() < 16) symbols.add(evidence.group());
                var names = Pattern.compile("[A-Za-z_$][a-z0-9_$]*[A-Z][A-Za-z0-9_$]*").matcher(Json.text(finding, "explanation"));
                while (names.find() && symbols.size() < 24) symbols.add(names.group());
            }
            var evidence = new LinkedHashMap<String, Object>();
            var head = new LinkedHashMap<String, Object>();
            head.put("complete", false); head.put("symbols", evidence);
            head.put("scope", "Occurrence counts cover the entire pinned file; excerpts are partial and cannot establish absence of other definitions.");
            heads.put(path, head);
            boolean located = false;
            for (int radius : List.of(24, 12, 6, 2)) {
                head.put("locations", locations(lines, positions, radius));
                head.put("locationRadius", radius);
                if (fits(payload, budget)) { located = true; break; }
            }
            if (!located) throw new java.io.IOException("Candidate location context exceeds the verification budget");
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
                if (!fits(payload, budget)) evidence.remove(symbol);
            }
            if (!fits(payload, budget)) throw new java.io.IOException("Verification context exceeds the input budget");
        }
        return Json.write(payload);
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

    private static boolean fits(Object value, int budget) throws Exception {
        return Json.write(value).getBytes(StandardCharsets.UTF_8).length <= budget;
    }
}
