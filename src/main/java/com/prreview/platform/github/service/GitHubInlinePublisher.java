package com.prreview.platform.github.service;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ReviewJob;
import com.prreview.platform.github.client.GitHubApiClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Publishes evidence-validated findings as owned, reconcilable inline review comments. */
public final class GitHubInlinePublisher {
    private final GitHubApiClient api;

    public GitHubInlinePublisher(GitHubApiClient api) { this.api = api; }

    public void publish(ReviewJob job, Map<String, Object> rawReport) throws Exception {
        var report = Json.object(Json.write(rawReport));
        var findings = Json.list(report.get("findings"));
        ensureCurrent(job);
        String actor = api.actor();
        var existing = new HashMap<String, Map<String, Object>>();
        boolean complete = false;
        for (int page = 1; page <= 30; page++) {
            var comments = Json.list(api.request(job.repository(), "GET", "repos/" + job.repository()
                    + "/pulls/" + job.number() + "/comments?per_page=100&page=" + page, null));
            for (Object value : comments) {
                var comment = Json.map(value);
                if (!actor.equals(Json.map(comment.get("user")).get("login"))) continue;
                String body = Json.text(comment, "body");
                int end = body.indexOf(" -->");
                if (body.startsWith("<!-- mcp-review-finding:") && end >= 0)
                    existing.put(body.substring(0, end + 4), comment);
            }
            if (comments.size() < 100) { complete = true; break; }
        }
        if (!complete) throw new java.io.IOException("Inline comment enumeration limit reached");
        var retained = new HashSet<String>();
        for (Object value : findings) retained.add(marker(job, Json.map(value)));
        String revisionPrefix = "<!-- mcp-review-finding:" + job.repositoryId() + ":" + job.number() + ":" + job.headSha() + ":";
        for (var entry : existing.entrySet()) {
            if (!entry.getKey().startsWith(revisionPrefix) || retained.contains(entry.getKey())) continue;
            String withdrawn = entry.getKey() + "\n**Not retained by the latest review of this revision**\n\n"
                    + "This earlier model finding is no longer supported by the latest review. "
                    + "See the current PR summary for coverage and verification limitations; this is not proof that the code is correct.";
            if (!withdrawn.equals(entry.getValue().get("body"))) {
                ensureCurrent(job);
                api.request(job.repository(), "PATCH", "repos/" + job.repository() + "/pulls/comments/"
                        + entry.getValue().get("id"), Map.of("body", withdrawn));
            }
        }
        var missing = new ArrayList<Object>();
        for (Object value : findings) {
            var finding = Json.map(value);
            String marker = marker(job, finding);
            String body = marker + "\n**" + GitHubReviewPublisher.escape(Json.text(finding, "severity"))
                    + " severity**\n\n" + GitHubReviewPublisher.escape(Json.text(finding, "explanation"))
                    + ("\n\n" + ("base".equals(finding.get("evidenceSide"))
                            ? "Evidence on the pinned base side:\n> "
                            : "Evidence at the pinned revision:\n> "))
                    + GitHubReviewPublisher.escape(Json.text(finding, "evidence"));
            var prior = existing.get(marker);
            if (prior != null) {
                if (!body.equals(prior.get("body"))) {
                    ensureCurrent(job);
                    api.request(job.repository(), "PATCH", "repos/" + job.repository()
                            + "/pulls/comments/" + prior.get("id"), Map.of("body", body));
                }
            } else missing.add(Map.of("path", finding.get("file"), "line", finding.get("line"),
                    "side", "base".equals(finding.get("evidenceSide")) ? "LEFT" : "RIGHT", "body", body));
        }
        // A lost response is reconciled by the owned finding markers on the next invocation.
        for (int offset = 0; offset < missing.size(); offset += 50) {
            ensureCurrent(job);
            api.request(job.repository(), "POST", "repos/" + job.repository() + "/pulls/" + job.number()
                    + "/reviews", Map.of("commit_id", job.headSha(), "event", "COMMENT",
                    "body", "Evidence-validated correctness findings for this pinned revision. Human review is still required.",
                    "comments", missing.subList(offset, Math.min(offset + 50, missing.size()))));
        }
        ensureCurrent(job);
    }

    public static String marker(ReviewJob job, Map<String, Object> finding) throws Exception {
        String identity = Json.write("base".equals(finding.get("evidenceSide"))
                ? List.of(finding.get("file"), "base", finding.get("line"), finding.get("evidence"))
                : List.of(finding.get("file"), finding.get("line"), finding.get("evidence")));
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(identity.getBytes(StandardCharsets.UTF_8)));
        return "<!-- mcp-review-finding:" + job.repositoryId() + ":" + job.number() + ":" + job.headSha() + ":" + digest + " -->";
    }

    private void ensureCurrent(ReviewJob job) throws Exception {
        var pr = Json.map(api.request(job.repository(), "GET", "repos/" + job.repository() + "/pulls/" + job.number(), null));
        if (!"open".equals(pr.get("state")) || Boolean.TRUE.equals(pr.get("draft"))
                || !job.headSha().equals(Json.map(pr.get("head")).get("sha"))
                || !job.baseSha().equals(Json.map(pr.get("base")).get("sha"))
                || !job.baseBranch().equals(Json.map(pr.get("base")).get("ref"))) throw new GitHubReviewPublisher.Outdated();
    }
}
