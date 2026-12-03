package com.prreview.agent.service;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Splits unified diffs without losing changed lines or their original coordinates. */
final class PatchSegments {
    private static final Pattern HUNK =
            Pattern.compile("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*");

    private record Line(String text, int oldLine, int newLine) {}

    static List<String> split(String patch, Predicate<String> fits) {
        var hunks = new ArrayList<List<Line>>();
        List<Line> hunk = null;
        int oldLine = 0, newLine = 0;
        for (String text : patch.split("\n")) {
            var match = HUNK.matcher(text);
            if (match.matches()) {
                oldLine = Integer.parseInt(match.group(1));
                newLine = Integer.parseInt(match.group(2));
                hunk = new ArrayList<>();
                hunks.add(hunk);
            } else if (hunk != null) {
                if (text.startsWith("\\")) continue; // No-newline marker, not source code.
                if (text.isEmpty() || " +-".indexOf(text.charAt(0)) < 0) return List.of();
                hunk.add(new Line(text, oldLine, newLine));
                if (!text.startsWith("+")) oldLine++;
                if (!text.startsWith("-")) newLine++;
            }
        }
        if (hunks.isEmpty()) return List.of();
        var result = new ArrayList<String>();
        for (var lines : hunks) {
            int start = 0;
            while (start < lines.size()) {
                // Binary search avoids quadratic serialization for very large new files.
                int low = start + 1, high = lines.size(), end = start;
                while (low <= high) {
                    int middle = low + (high - low) / 2;
                    if (fits.test(render(lines.subList(start, middle)))) {
                        end = middle;
                        low = middle + 1;
                    } else high = middle - 1;
                }
                if (end == start) return List.of(); // Never truncate an oversized source line.
                result.add(render(lines.subList(start, end)));
                // Retain nearby lines across boundaries when there is room to make progress.
                start = end == lines.size() ? end : Math.max(start + 1, end - 3);
            }
        }
        // A file with many small hunks must not turn each hunk into a separate model call.
        // Pack adjacent slices using the same serialized-context predicate as the planner.
        var packed = new ArrayList<String>();
        String current = "";
        for (String part : result) {
            String trial = current.isEmpty() ? part : current + "\n" + part;
            if (fits.test(trial)) current = trial;
            else {
                if (!current.isEmpty()) packed.add(current);
                current = part;
            }
        }
        if (!current.isEmpty()) packed.add(current);
        return packed;
    }

    private static String render(List<Line> lines) {
        var first = lines.getFirst();
        long oldCount = lines.stream().filter(line -> !line.text().startsWith("+")).count();
        long newCount = lines.stream().filter(line -> !line.text().startsWith("-")).count();
        var result = new StringBuilder("@@ -")
                .append(first.oldLine()).append(',').append(oldCount)
                .append(" +").append(first.newLine()).append(',').append(newCount).append(" @@");
        for (var line : lines) result.append('\n').append(line.text());
        return result.toString();
    }
}
