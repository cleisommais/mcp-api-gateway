package com.prreview.platform.github.service;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ReviewJob;
import com.prreview.platform.github.client.GitHubApiClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Reports review results as a check; it is advisory (neutral) unless REVIEW_CHECK_BLOCKING=true. */
public final class GitHubCheckPublisher {
    public static final String NAME = "MCP PR review";
    private final GitHubApiClient api;
    private Long id;
    private boolean finished;

    public GitHubCheckPublisher(GitHubApiClient api) {
        this.api = api;
    }

    public void start(ReviewJob job) throws Exception {
        String slug = api.actor().replaceFirst("\\[bot\\]$", "");
        for (int page = 1; page <= 30; page++) {
            var response = Json.map(api.request(job.repository(), "GET", "repos/" + job.repository()
                    + "/commits/" + job.headSha() + "/check-runs?per_page=100&page=" + page, null));
            var runs = Json.list(response.get("check_runs"));
            for (Object value : runs) {
                var run = Json.map(value);
                if (NAME.equals(run.get("name")) && job.id().toString().equals(run.get("external_id"))
                        && slug.equals(Json.map(run.get("app")).get("slug"))) {
                    id = ((Number) run.get("id")).longValue();
                    update(job, Map.of("status", "in_progress", "output", Map.of("title", "Review in progress",
                            "summary", "Reviewing the pinned revision. When configured as required, this check must pass before merge.")));
                    return;
                }
            }
            if (runs.size() < 100) {
                var created = Json.map(api.request(job.repository(), "POST", "repos/" + job.repository()
                        + "/check-runs", Map.of("name", NAME, "head_sha", job.headSha(),
                        "external_id", job.id().toString(), "status", "in_progress",
                        "started_at", Instant.now().toString(), "output", Map.of("title", "Review in progress",
                                "summary", "Analyzing the pinned pull request revision."))));
                id = ((Number) created.get("id")).longValue();
                return;
            }
        }
        throw new java.io.IOException("Check enumeration limit reached");
    }

    public void complete(ReviewJob job, Map<String, Object> report, long commentId) throws Exception {
        ensureCurrent(job);
        String assessment = conclusion(report);
        update(job, Map.of("status", "completed", "conclusion", published(assessment),
                "completed_at", Instant.now().toString(),
                "details_url", "https://github.com/" + job.repository() + "/pull/" + job.number()
                        + "#issuecomment-" + commentId,
                "output", Map.of("title", "success".equals(assessment)
                        ? "Review completed without HIGH/CRITICAL findings"
                        : "Review requires attention (advisory, does not block merge)",
                        "summary", GitHubReviewPublisher.summary(job.headSha(), report, ""))));
        ensureCurrent(job);
        finished = true;
    }

    public void failIfUnfinished(ReviewJob job) throws Exception {
        if (id == null || finished) return;
        update(job, Map.of("status", "completed", "conclusion", published("failure"),
                "completed_at", Instant.now().toString(), "output", Map.of("title", "Review did not complete",
                        "summary", "No passing review is available for this job. Inspect the review API for failure details.")));
        finished = true;
    }

    /** Advisory by default: GitHub treats neutral as passing, so findings never block a merge. */
    static String published(String assessment) {
        boolean blocking = "true".equalsIgnoreCase(System.getenv("REVIEW_CHECK_BLOCKING"));
        return blocking || "success".equals(assessment) ? assessment : "neutral";
    }

    public static String conclusion(Map<String, Object> raw) throws Exception {
        var report = Json.object(Json.write(raw));
        if (!"complete".equals(report.get("status")) || !Boolean.TRUE.equals(report.get("current"))
                || !Boolean.TRUE.equals(report.get("enumerationComplete"))) return "failure";
        for (Object item : Json.list(report.get("coverage")))
            if (!List.of("analyzed", "excluded").contains(Json.map(item).get("status"))) return "failure";
        if (!Json.list(report.getOrDefault("errors", List.of())).isEmpty()
                || !Json.list(report.getOrDefault("rejectedFindings", List.of())).isEmpty()) return "failure";
        if (report.get("verification") instanceof Map<?, ?> verification
                && !"candidate-checks-complete".equals(verification.get("status"))) return "failure";
        for (Object item : Json.list(report.get("findings")))
            if (List.of("HIGH", "CRITICAL").contains(Json.map(item).get("severity"))) return "failure";
        for (Object item : Json.list(report.getOrDefault("unanchoredCandidates", List.of())))
            if (List.of("HIGH", "CRITICAL").contains(Json.map(item).get("severity"))) return "failure";
        return "success";
    }

    private void update(ReviewJob job, Object payload) throws Exception {
        if (id == null) throw new IllegalStateException("Check has not started");
        api.request(job.repository(), "PATCH", "repos/" + job.repository() + "/check-runs/" + id, payload);
    }

    private void ensureCurrent(ReviewJob job) throws Exception {
        var pr = Json.map(api.request(job.repository(), "GET", "repos/" + job.repository() + "/pulls/" + job.number(), null));
        if (!"open".equals(pr.get("state")) || Boolean.TRUE.equals(pr.get("draft"))
                || !job.headSha().equals(Json.map(pr.get("head")).get("sha"))
                || !job.baseSha().equals(Json.map(pr.get("base")).get("sha"))
                || !job.baseBranch().equals(Json.map(pr.get("base")).get("ref")))
            throw new GitHubReviewPublisher.Outdated();
    }
}
