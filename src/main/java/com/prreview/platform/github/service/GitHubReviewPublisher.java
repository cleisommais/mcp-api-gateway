package com.prreview.platform.github.service;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ReviewJob;
import com.prreview.platform.github.client.GitHubApiClient;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Controlled writes stay outside MCP/model tools and reconcile a bot-owned marker. */
public final class GitHubReviewPublisher {
    public static final class Outdated extends Exception {}

    public static final class Uncertain extends Exception {}

    private final GitHubApiClient api;

    public GitHubReviewPublisher(GitHubApiClient api) {
        this.api = api;
    }

    public long publish(ReviewJob job, Map<String, Object> report, boolean recovering)
            throws Exception {
        return publish(job, report, recovering, () -> {});
    }

    @FunctionalInterface
    public interface BeforeWrite {
        void run() throws Exception;
    }

    public long publish(
            ReviewJob job, Map<String, Object> report, boolean recovering, BeforeWrite beforeWrite)
            throws Exception {
        ensureCurrent(job);
        String marker = "<!-- mcp-review-poc:" + job.repositoryId() + ":" + job.number() + " -->";
        String actor = api.actor();
        Long existing = find(job, marker, actor);
        if (existing == null && recovering) throw new Uncertain();
        String body = summary(job, report, marker);
        long id;
        beforeWrite.run();
        try {
            var response =
                    Json.map(
                            api.request(
                                    job.repository(),
                                    existing == null ? "POST" : "PATCH",
                                    "repos/"
                                            + job.repository()
                                            + (existing == null
                                                    ? "/issues/" + job.number() + "/comments"
                                                    : "/issues/comments/" + existing),
                                    Map.of("body", body)));
            id = ((Number) response.get("id")).longValue();
        } catch (IOException error) {
            if (error instanceof GitHubApiClient.RequestException response
                    && response.status() >= 400
                    && response.status() < 500) throw error;
            // A response may be lost after GitHub committed the write. Never blindly POST again.
            Long reconciled = find(job, marker, actor);
            if (reconciled == null) throw new Uncertain();
            id = reconciled;
        }
        try {
            ensureCurrent(job);
        } catch (Outdated changed) {
            api.request(
                    job.repository(),
                    "PATCH",
                    "repos/" + job.repository() + "/issues/comments/" + id,
                    Map.of(
                            "body",
                            marker
                                    + "\n**Outdated POC review** for commit `"
                                    + job.headSha()
                                    + "`. The PR changed during publication."));
            throw changed;
        }
        return id;
    }

    private void ensureCurrent(ReviewJob job) throws Exception {
        var pr =
                Json.map(
                        api.request(
                                job.repository(),
                                "GET",
                                "repos/" + job.repository() + "/pulls/" + job.number(),
                                null));
        if (!"open".equals(pr.get("state"))
                || Boolean.TRUE.equals(pr.get("draft"))
                || !job.headSha().equals(Json.map(pr.get("head")).get("sha"))
                || !job.baseSha().equals(Json.map(pr.get("base")).get("sha"))
                || !job.baseBranch().equals(Json.map(pr.get("base")).get("ref")))
            throw new Outdated();
    }

    private Long find(ReviewJob job, String marker, String actor) throws Exception {
        for (int page = 1; page <= 30; page++) {
            var comments =
                    Json.list(
                            api.request(
                                    job.repository(),
                                    "GET",
                                    "repos/"
                                            + job.repository()
                                            + "/issues/"
                                            + job.number()
                                            + "/comments?per_page=100&page="
                                            + page,
                                    null));
            for (Object item : comments) {
                var comment = Json.map(item);
                if (actor.equals(Json.map(comment.get("user")).get("login"))
                        && Json.text(comment, "body").startsWith(marker)) {
                    return ((Number) comment.get("id")).longValue();
                }
            }
            if (comments.size() < 100) return null;
        }
        throw new IOException("Comment enumeration limit reached; publication was not attempted");
    }

    static String summary(ReviewJob job, Map<String, Object> report, String marker) {
        return summary(job.headSha(), report, marker);
    }

    public static String summary(String headSha, Map<String, Object> report, String marker) {
        // Fresh reports contain Java records; recovered reports contain JSON maps.
        // Normalize both at this boundary so the first publication and a retry behave identically.
        try {
            report = Json.object(Json.write(report));
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Report cannot be rendered", invalid);
        }
        var result =
                new StringBuilder(marker)
                        .append("\n## Automated POC review\n\nAnalyzed commit `")
                        .append(headSha)
                        .append("`. Static analysis only; human review is still required.\n\n")
                        .append("Coverage status: **")
                        .append(escape(String.valueOf(report.get("status"))))
                        .append("**; files enumerated: ")
                        .append(report.get("enumeratedFiles"))
                        .append(".\n\n");
        if (report.get("verification") instanceof Map<?, ?> verification) {
            result.append("Review mode: **verified**; candidate-check status: **")
                    .append(escape(String.valueOf(verification.get("status"))))
                    .append("**. ")
                    .append(
                            "This checks primary candidates only, not missed defects. Inspect the"
                                    + " saved report for preserved primary findings and"
                                    + " disagreements.\n\n");
        }
        long partialFiles = Json.list(report.get("coverage")).stream().map(Json::map)
                .filter(entry -> !List.of("analyzed", "excluded").contains(entry.get("status"))).count();
        long excludedFiles = Json.list(report.get("coverage")).stream().map(Json::map)
                .filter(entry -> "excluded".equals(entry.get("status"))).count();
        if (report.get("candidateOutcomes") instanceof Map<?, ?> rawOutcomes) {
            var outcomes = Json.map(rawOutcomes);
            result.append("Candidate outcomes: **").append(outcomes.get("published")).append(" published**");
            if (outcomes.get("publishedUnverified") instanceof Number unverified && unverified.intValue() > 0)
                result.append(" (").append(unverified).append(" not confirmed by the verifier; may be false positives)");
            if (outcomes.get("publishedUnanchored") instanceof Number loose && loose.intValue() > 0)
                result.append(", ").append(loose).append(" listed without a verified diff line");
            result.append(", ")
                    .append(outcomes.get("refuted")).append(" refuted and ")
                    .append(outcomes.getOrDefault("withheldUnproven", 0))
                    .append(" withheld as unproven (not posted, as low-confidence comments are). Files: **")
                    .append(partialFiles).append(" not reviewed due to errors**, ")
                    .append(excludedFiles).append(" excluded by policy.\n\n");
        }
        var findings = Json.list(report.get("findings"));
        var unanchored = Json.list(report.getOrDefault("unanchoredCandidates", List.of()));
        long pending =
                Json.list(report.get("coverage")).stream()
                        .map(Json::map)
                        .filter(
                                entry ->
                                        !List.of("analyzed", "excluded")
                                                .contains(entry.get("status")))
                        .count();
        boolean complete = "complete".equals(report.get("status"))
                && Boolean.TRUE.equals(report.get("current"))
                && Boolean.TRUE.equals(report.get("enumerationComplete")) && pending == 0;
        result.append("### ").append(!complete ? "🔵 Needs a closer look"
                : findings.isEmpty() && unanchored.isEmpty() ? "🟢 No validated issues found"
                : "🟡 Changes recommended").append("\n\n");
        if (report.get("overallSeverity") instanceof String severity)
            result.append("**Highest reported severity: ").append(escape(severity)).append("**")
                    .append(complete ? ".\n\n" : " (review coverage is incomplete).\n\n");
        if (report.get("changeTitle") instanceof String title && !title.isBlank())
            result.append(escape(title)).append("\n\n");
        if (report.get("changeOverview") instanceof Map<?, ?> rawOverview) {
            var overview = Json.map(rawOverview);
            result.append("#### What changed in this PR\n\n")
                    .append(escape(Json.text(overview, "overview"))).append("\n\n");
            for (Object bullet : Json.list(overview.get("changes")))
                result.append("- ").append(escape(String.valueOf(bullet))).append('\n');
            result.append("\n");
        }
        if (!findings.isEmpty()) {
            var counts = new java.util.LinkedHashMap<String, Long>();
            for (String severity : List.of("CRITICAL", "HIGH", "MEDIUM", "LOW")) {
                long count = findings.stream().map(Json::map).filter(f -> severity.equals(f.get("severity"))).count();
                if (count > 0) counts.put(severity, count);
            }
            result.append("**").append(findings.size()).append(" finding(s)** — ");
            result.append(counts.entrySet().stream().map(e -> e.getValue() + " " + e.getKey())
                    .collect(java.util.stream.Collectors.joining(", "))).append(".\n\n");
            result.append("#### Findings\n\n");
        }
        if (findings.isEmpty() && unanchored.isEmpty()) {
            result.append(
                    complete
                            ? "No validated issues found in the current PR revision.\n"
                            : "Review incomplete or outdated; no validated findings were produced. "
                                    + "Do not treat this as a clean review.\n");
            result.append("This is not an approval or a guarantee that the change is correct.\n");
        }
        for (Object item : findings) {
            var finding = Json.map(item);
            boolean baseEvidence = "base".equals(finding.get("evidenceSide"));
            String location = escape(Json.text(finding, "file")) + ":" + finding.get("line")
                    + (baseEvidence ? " (base)" : "");
            if ("github".equals(report.get("platform"))
                    && String.valueOf(report.get("repository")).matches("[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+")
                    && (baseEvidence
                            ? Objects.equals(finding.get("baseSha"), report.get("baseSha"))
                                    && String.valueOf(report.get("baseSha")).matches("[a-fA-F0-9]{40}")
                            : headSha.matches("[a-fA-F0-9]{40}"))) {
                String encodedPath = java.net.URLEncoder.encode(Json.text(finding, "file"),
                        java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20").replace("%2F", "/");
                String linkSha = baseEvidence ? String.valueOf(finding.get("baseSha")) : headSha;
                location = "[" + location + "](https://github.com/" + report.get("repository")
                        + "/blob/" + linkSha + "/" + encodedPath + "#L" + finding.get("line") + ")";
            }
            String text =
                    "- **"
                            + escape(Json.text(finding, "severity"))
                            + "** "
                            + location
                            + " - "
                            + escape(Json.text(finding, "explanation"))
                            + (baseEvidence
                                    ? "\n  Base evidence at line " + finding.get("line") + ": “"
                                            + escape(Json.text(finding, "evidence")) + "”"
                                    : "")
                            + "\n";
            if (result.length() + text.length() > 55_000) {
                result.append("\nAdditional findings remain in the saved local report.\n");
                break;
            }
            result.append(text);
        }
        if (!unanchored.isEmpty()) {
            result.append("\n#### Findings without a verified diff line (").append(unanchored.size()).append(")\n\n")
                    .append("The model reported these issues, but its quoted code did not match the diff, so they")
                    .append(" cannot be posted inline. They are unverified and may be false positives.\n\n");
            for (Object item : unanchored) {
                if (result.length() > 54_000) {
                    result.append("- Additional unanchored findings are listed in the saved report.\n");
                    break;
                }
                var candidate = Json.map(item);
                result.append("- **").append(escape(String.valueOf(candidate.getOrDefault("severity", "UNRATED"))))
                        .append("** ").append(escape(clip(String.valueOf(candidate.get("file")), 200))).append(':')
                        .append(candidate.get("line")).append(" - ")
                        .append(escape(clip(String.valueOf(candidate.getOrDefault("claim", "claim unavailable")), 500)))
                        .append('\n');
            }
        }
        result.append("\nFiles requiring further analysis: ")
                .append(pending)
                .append(". Model: ")
                .append(escape(String.valueOf(report.get("model"))))
                .append(".\n");
        if (pending > 0) {
            var reasons = new java.util.LinkedHashMap<String, Integer>();
            for (Object item : Json.list(report.get("coverage"))) {
                var entry = Json.map(item);
                if (!List.of("analyzed", "excluded").contains(entry.get("status")))
                    reasons.merge(String.valueOf(entry.getOrDefault("reason", "Unspecified")), 1, Integer::sum);
            }
            result.append("\nCoverage limitations:\n");
            for (var reason : reasons.entrySet()) {
                if (result.length() > 58_000) break;
                result.append("- ").append(reason.getValue()).append(" file(s): ")
                        .append(escape(clip(reason.getKey(), 300))).append(".\n");
            }
        }
        var errors = Json.list(report.getOrDefault("errors", List.of()));
        var refuted = Json.list(report.getOrDefault("refutedCandidates", List.of()));
        if (!refuted.isEmpty() && result.length() < 50_000) {
            result.append("\n<details>\n<summary>Refuted candidates withheld (").append(refuted.size())
                    .append(")</summary>\n\n");
            for (Object item : refuted) {
                if (result.length() > 54_000) {
                    result.append("- Additional refuted candidates are listed in the saved report.\n");
                    break;
                }
                var candidate = Json.map(item);
                result.append("- ").append(escape(clip(String.valueOf(candidate.get("file")), 200))).append(':')
                        .append(candidate.get("line")).append(" — ")
                        .append(escape(clip(String.valueOf(candidate.get("claim")), 200))).append('\n');
            }
            result.append("\n</details>\n");
        }
        if (!errors.isEmpty()) {
            result.append("\nInference/validation errors (first three):\n");
            for (Object error : errors.subList(0, Math.min(errors.size(), 3)))
                result.append("- ").append(escape(clip(String.valueOf(error), 300))).append('\n');
        }
        if (report.get("patchSegments") instanceof Map<?, ?> segments && !segments.isEmpty())
            result.append("\nLarge patches were reviewed in separate segments for ")
                    .append(segments.size())
                    .append(" file(s). Interactions across segments may require further human analysis.\n");
        if (report.get("changedFiles") instanceof List<?> changed && !changed.isEmpty()) {
            var coverage = new java.util.HashMap<String, String>();
            for (Object item : Json.list(report.get("coverage"))) {
                var row = Json.map(item);
                coverage.put(String.valueOf(row.get("file")), String.valueOf(row.get("status")));
            }
            var fileSummaries = report.get("fileSummaries") instanceof Map<?, ?> map ? Json.map(map) : Map.<String, Object>of();
            var fileReviews = report.get("fileReviews") instanceof Map<?, ?> map ? Json.map(map) : Map.<String, Object>of();
            result.append("\n<details>\n<summary>Files in this revision and review coverage</summary>\n\n")
                    .append("| File | Change | Lines | Coverage | Severity | Description |\n| --- | --- | --- | --- | --- | --- |\n");
            int shown = 0;
            for (Object item : changed) {
                if (result.length() > 58_000) break;
                var file = Json.map(item);
                String path = String.valueOf(file.get("file"));
                result.append("| ").append(escape(clip(path, 200))).append(" | ")
                        .append(escape(String.valueOf(file.get("change")))).append(" | +")
                        .append(file.get("additions")).append(" / -").append(file.get("deletions"))
                        .append(" | ").append(escape(coverage.getOrDefault(path, "pending"))).append(" | ");
                Object descriptions = fileSummaries.get(path);
                result.append(fileReviews.get(path) instanceof Map<?, ?> review
                        ? escape(String.valueOf(review.get("severity"))) : "NONE").append(" | ");
                if (descriptions instanceof List<?> list)
                    result.append(escape(clip(list.stream().map(String::valueOf).distinct()
                            .collect(java.util.stream.Collectors.joining(" ")), 900)));
                else result.append("Description unavailable");
                result.append(" |\n");
                shown++;
            }
            if (shown < changed.size()) result.append("\nAdditional files are listed in the saved report.\n");
            result.append("\n</details>\n");
        }
        return result.toString();
    }

    private static String clip(String text, int maximum) {
        return text.length() <= maximum ? text : text.substring(0, maximum) + "...";
    }

    static String escape(String value) {
        return value.replace('\r', ' ')
                .replace('\n', ' ')
                .replace("@", "@\u200b")
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\\", "\\\\")
                .replace("`", "\\`")
                .replace("[", "\\[")
                .replace("]", "\\]")
                .replace("(", "\\(")
                .replace(")", "\\)")
                .replace("*", "\\*")
                .replace("_", "\\_")
                .replace("!", "\\!")
                .replace("|", "\\|");
    }
}
