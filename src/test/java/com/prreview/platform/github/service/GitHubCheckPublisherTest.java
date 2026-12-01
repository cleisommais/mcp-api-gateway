package com.prreview.platform.github.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.prreview.platform.github.client.GitHubApiClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.*;

class GitHubCheckPublisherTest {
    private static Map<String, Object> report() {
        var report = new LinkedHashMap<String, Object>(GitHubReviewPublisherTest.report());
        report.put("current", true);
        report.put("enumerationComplete", true);
        report.put("findings", List.of());
        return report;
    }

    @Test
    void onlyCompleteCurrentReviewsWithoutSevereFindingsPass() throws Exception {
        assertEquals("success", GitHubCheckPublisher.conclusion(report()));
        for (String severity : List.of("LOW", "MEDIUM", "HIGH", "CRITICAL")) {
            var report = report();
            report.put("findings", List.of(Map.of("severity", severity)));
            assertEquals(List.of("HIGH", "CRITICAL").contains(severity) ? "failure" : "success",
                    GitHubCheckPublisher.conclusion(report));
        }
        for (var invalid : List.of(Map.of("status", "partial"), Map.of("status", "outdated"),
                Map.of("current", false), Map.of("enumerationComplete", false),
                Map.of("coverage", List.of(Map.of("status", "pending"))),
                Map.of("errors", List.of("inference failed")),
                Map.of("rejectedFindings", List.of(Map.of("reason", "bad evidence"))),
                Map.of("verification", Map.of("status", "incomplete-or-disputed")))) {
            var report = report();
            report.putAll(invalid);
            assertEquals("failure", GitHubCheckPublisher.conclusion(report));
        }
        var verified = report();
        verified.put("verification", Map.of("status", "candidate-checks-complete"));
        assertEquals("success", GitHubCheckPublisher.conclusion(verified));
    }

    @Test
    void retryReusesOnlyThisJobsCheckFromThisApp() throws Exception {
        try (var fixture = new Api()) {
            var job = GitHubReviewPublisherTest.job();
            fixture.runs.add(new HashMap<>(Map.of("id", 9, "name", GitHubCheckPublisher.NAME,
                    "external_id", job.id().toString(), "app", Map.of("slug", "other-app"))));
            var publisher = new GitHubCheckPublisher(fixture.client());
            publisher.start(job);
            new GitHubCheckPublisher(fixture.client()).start(job);
            assertEquals(1, fixture.posts);
            publisher.complete(job, report(), 77);
            publisher.failIfUnfinished(job);
            assertEquals("success", fixture.runs.getLast().get("conclusion"));
            assertEquals("completed", fixture.runs.getLast().get("status"));
            assertEquals(job.headSha(), fixture.runs.getLast().get("head_sha"));
            assertTrue(fixture.runs.getLast().get("details_url").toString().endsWith("#issuecomment-77"));
        }
    }

    @Test
    void failureAndRevisionRaceCannotLeaveAPassingCheck() throws Exception {
        for (boolean race : List.of(false, true)) {
            try (var fixture = new Api()) {
                var job = GitHubReviewPublisherTest.job();
                var publisher = new GitHubCheckPublisher(fixture.client());
                publisher.start(job);
                if (race) {
                    fixture.changeAfterCompletion = true;
                    assertThrows(GitHubReviewPublisher.Outdated.class,
                            () -> publisher.complete(job, report(), 77));
                }
                publisher.failIfUnfinished(job);
                // Advisory checks never claim success for an unfinished review, but do not block the merge.
                assertEquals("neutral", fixture.runs.getLast().get("conclusion"));
            }
        }
    }

    private static final class Api implements AutoCloseable {
        final HttpServer server;
        final List<Map<String, Object>> runs = new ArrayList<>();
        int posts;
        boolean changed, changeAfterCompletion;

        Api() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String method = exchange.getRequestMethod();
                String path = exchange.getRequestURI().getPath();
                Object response;
                if (path.contains("/pulls/")) {
                    var job = GitHubReviewPublisherTest.job();
                    response = Map.of("state", "open", "draft", false,
                            "head", Map.of("sha", changed ? "c".repeat(40) : job.headSha()),
                            "base", Map.of("sha", job.baseSha(), "ref", job.baseBranch()));
                } else if (method.equals("GET")) response = Map.of("check_runs", runs);
                else {
                    var payload = Json.object(new String(exchange.getRequestBody().readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8));
                    if (method.equals("POST")) {
                        posts++;
                        var run = new HashMap<>(payload);
                        run.put("id", 55);
                        run.put("app", Map.of("slug", "poc"));
                        runs.add(run);
                    } else {
                        runs.getLast().putAll(payload);
                        if ("completed".equals(payload.get("status")) && changeAfterCompletion) changed = true;
                    }
                    response = runs.getLast();
                }
                byte[] bytes = Json.write(response).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (var output = exchange.getResponseBody()) { output.write(bytes); }
            });
            server.start();
        }

        GitHubApiClient client() {
            return new GitHubApiClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                    new GitHubApiClient.Credential() {
                        public String token(String repository) { return "synthetic"; }
                        public String actor() { return "poc[bot]"; }
                    });
        }

        public void close() { server.stop(0); }
    }
}
