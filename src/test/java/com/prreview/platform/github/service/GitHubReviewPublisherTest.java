package com.prreview.platform.github.service;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ReviewJob;
import com.prreview.platform.github.client.GitHubApiClient;
import com.prreview.support.GitHubFixture;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.*;

public class GitHubReviewPublisherTest {
    @Test
    void listsAllFiftyFourFilesWhenTheCommentFitsThePlatformLimit() {
        var rich = new LinkedHashMap<String, Object>(report());
        var files = new ArrayList<Object>();
        var coverage = new ArrayList<Object>();
        var summaries = new HashMap<String, Object>();
        for (int i = 0; i < 54; i++) {
            String path = "src/file" + i + ".ts";
            files.add(Map.of("file", path, "change", "modified", "additions", 1, "deletions", 1));
            coverage.add(Map.of("file", path, "status", "analyzed"));
            summaries.put(path, List.of("Updates the request validation."));
        }
        rich.put("findings", List.of()); rich.put("changedFiles", files);
        rich.put("coverage", coverage); rich.put("fileSummaries", summaries);
        rich.put("enumeratedFiles", 54); rich.put("current", true); rich.put("enumerationComplete", true);
        String body = GitHubReviewPublisher.summary(job(), rich, "marker");
        assertTrue(body.contains("src/file53.ts"));
        assertFalse(body.contains("Additional files are listed"));
        assertTrue(body.length() < 65_536);
    }

    static ReviewJob job() {
        return new ReviewJob(
                UUID.randomUUID(),
                17,
                GitHubFixture.REPOSITORY,
                1,
                42,
                GitHubFixture.BASE,
                GitHubFixture.HEAD,
                "main",
                "running",
                1,
                null,
                "none",
                null);
    }

    static Map<String, Object> report() {
        return Map.of(
                "status",
                "complete",
                "enumeratedFiles",
                1,
                "model",
                "fixture",
                "coverage",
                List.of(Map.of("status", "analyzed")),
                "findings",
                List.of(
                        Map.of(
                                "file",
                                "Example.java",
                                "line",
                                1,
                                "severity",
                                "MEDIUM",
                                "explanation",
                                "Incorrect result @someone <img> ![x](https://example.invalid)")));
    }

    @Test
    void rendersAssessmentPinnedLocationsAndFileCoverage() {
        var rich = new LinkedHashMap<>(report());
        rich.put("current", true);
        rich.put("enumerationComplete", true);
        rich.put("platform", "github");
        rich.put("repository", "owner/repo");
        rich.put("changeTitle", "Add customer routes");
        rich.put("changedFiles", List.of(Map.of("file", "Example.java", "change", "modified", "additions", 4, "deletions", 2)));
        rich.put("coverage", List.of(Map.of("file", "Example.java", "status", "analyzed")));
        String body = GitHubReviewPublisher.summary(job(), rich, "marker");
        assertTrue(body.contains("Changes recommended"));
        assertTrue(body.contains("1 MEDIUM"));
        assertTrue(body.contains("/blob/" + job().headSha() + "/Example.java#L1"));
        assertTrue(body.contains("| Example.java | modified | +4 / -2 | analyzed |"));
        rich.put("status", "partial");
        assertTrue(GitHubReviewPublisher.summary(job(), rich, "marker").contains("Needs a closer look"));
    }

    @Test
    void rendersDeletionEvidenceAgainstTheValidatedBaseRevision() {
        var rich = new LinkedHashMap<String, Object>(report());
        var job = job();
        rich.put("platform", "github");
        rich.put("repository", job.repository());
        rich.put("baseSha", job.baseSha());
        rich.put("headSha", job.headSha());
        rich.put("findings", List.of(Map.of(
                "file", "Gone.java", "line", 4, "severity", "HIGH",
                "evidenceSide", "base", "baseSha", job.baseSha(), "evidence", "old();",
                "explanation", "Removing this call leaves the resource open.")));

        String body = GitHubReviewPublisher.summary(job, rich, "marker");
        assertTrue(body.contains("/blob/" + job.baseSha() + "/Gone.java#L4"));
        assertTrue(body.contains("Gone.java:4 (base)"));
        assertTrue(body.contains("Base evidence at line 4:"));
        assertTrue(body.contains("old\\(\\);"));
        assertFalse(body.contains("/blob/" + job.headSha() + "/Gone.java#L4"));
    }

    @Test
    void publishesDeletedLineCommentsOnTheLeftSide() throws Exception {
        var job = job();
        var submitted = new java.util.concurrent.atomic.AtomicReference<Map<String, Object>>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            Object response;
            if (exchange.getRequestMethod().equals("GET") && path.endsWith("/comments")) {
                response = List.of();
            } else if (exchange.getRequestMethod().equals("GET")) {
                response = Map.of("state", "open", "draft", false,
                        "head", Map.of("sha", job.headSha()),
                        "base", Map.of("sha", job.baseSha(), "ref", job.baseBranch()));
            } else {
                submitted.set(Json.object(new String(exchange.getRequestBody().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8)));
                response = Map.of("id", 1);
            }
            byte[] bytes = Json.write(response).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        try {
            var api = new GitHubApiClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                    new GitHubApiClient.Credential() {
                        @Override public String token(String repository) { return "synthetic"; }
                        @Override public String actor() { return "poc[bot]"; }
                    });
            var finding = Map.<String, Object>of(
                    "file", "Gone.java", "line", 4, "severity", "HIGH",
                    "evidenceSide", "base", "baseSha", job.baseSha(),
                    "evidence", "old();", "explanation", "Deleted call causes a failure.");
            new GitHubInlinePublisher(api).publish(job, Map.of("findings", List.of(finding)));
            var inline = Json.map(Json.list(submitted.get().get("comments")).getFirst());
            assertEquals("LEFT", inline.get("side"));
            assertEquals(4, inline.get("line"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void partialSummaryExplainsCoverageLimitsAndInferenceFailure() {
        var partial = new LinkedHashMap<>(report());
        partial.put("status", "partial");
        partial.put("findings", List.of());
        partial.put("coverage", List.of(
                Map.of("status", "pending", "reason", "Review batch limit reached"),
                Map.of("status", "pending", "reason", "Review batch limit reached"),
                Map.of("status", "pending", "reason", "Model call or JSON validation failed")));
        partial.put("errors", List.of("Batch 3: IncompleteGeneration: output limit @someone <x>"));
        String body = GitHubReviewPublisher.summary(job(), partial, "marker");
        assertTrue(body.contains("2 file(s): Review batch limit reached"));
        assertTrue(body.contains("IncompleteGeneration"));
        assertTrue(body.contains("Do not treat this as a clean review"));
        assertFalse(body.contains("@someone"));
        assertFalse(body.contains("<x>"));
    }

    @Test
    void publishesFreshTypedRecordsAsWellAsRecoveredJson() throws Exception {
        var fresh = new LinkedHashMap<String, Object>(report());
        fresh.put(
                "coverage",
                List.of(
                        new com.prreview.domain.model.Coverage(
                                "Example.java", "analyzed", "validated")));
        fresh.put(
                "findings",
                List.of(
                        new com.prreview.domain.model.Finding(
                                "Example.java", 1, "MEDIUM", "Incorrect result", "return 1;")));
        try (var fixture = new Api()) {
            var publisher = new GitHubReviewPublisher(fixture.access());
            assertEquals(77L, publisher.publish(job(), fresh, false));
            assertEquals(77L, publisher.publish(job(), Json.object(Json.write(fresh)), true));
            assertEquals(1, fixture.posts);
            assertEquals(1, fixture.patches);
            assertTrue(
                    fixture.comments
                            .getFirst()
                            .get("body")
                            .toString()
                            .contains("Incorrect result"));
        }
    }

    @Test
    void createsOneBotSummaryAndReusesItOnRetry() throws Exception {
        try (var fixture = new Api()) {
            var publisher = new GitHubReviewPublisher(fixture.access());
            var job = job();
            long id = publisher.publish(job, report(), false);
            assertEquals(id, publisher.publish(job, report(), true));
            assertEquals(1, fixture.posts);
            assertEquals(1, fixture.patches);
            String body = (String) fixture.comments.getFirst().get("body");
            assertTrue(body.contains(job.headSha()));
            assertFalse(body.contains("@someone"));
            assertFalse(body.contains("<img>"));
            assertTrue(body.contains("human review"));
        }
    }

    @Test
    void reconcilesResponseLostAfterCommentCreationWithoutAnotherPost() throws Exception {
        try (var fixture = new Api()) {
            fixture.failAfterCreate = true;
            assertEquals(
                    77,
                    new GitHubReviewPublisher(fixture.access()).publish(job(), report(), false));
            assertEquals(1, fixture.posts);
            assertEquals(1, fixture.comments.size());
        }
    }

    @Test
    void uncertainMissingCommentDoesNotBlindlyRepost() throws Exception {
        try (var fixture = new Api()) {
            assertThrows(
                    GitHubReviewPublisher.Uncertain.class,
                    () ->
                            new GitHubReviewPublisher(fixture.access())
                                    .publish(job(), report(), true));
            assertEquals(0, fixture.posts);
        }
    }

    @Test
    void ignoresAnotherActorsCopiedMarker() throws Exception {
        try (var fixture = new Api()) {
            fixture.comments.add(
                    new HashMap<>(
                            Map.of(
                                    "id",
                                    22,
                                    "user",
                                    Map.of("login", "other-user"),
                                    "body",
                                    "<!-- mcp-review-poc:17:1 -->\nSpoofed")));
            new GitHubReviewPublisher(fixture.access()).publish(job(), report(), false);
            assertEquals(1, fixture.posts);
            assertEquals(0, fixture.patches);
        }
    }

    @Test
    void preventsOldSnapshotAndMarksRaceDuringPublicationOutdated() throws Exception {
        try (var fixture = new Api()) {
            fixture.changed = true;
            assertThrows(
                    GitHubReviewPublisher.Outdated.class,
                    () ->
                            new GitHubReviewPublisher(fixture.access())
                                    .publish(job(), report(), false));
            assertEquals(0, fixture.posts);
            fixture.changed = false;
            fixture.changeAfterWrite = true;
            assertThrows(
                    GitHubReviewPublisher.Outdated.class,
                    () ->
                            new GitHubReviewPublisher(fixture.access())
                                    .publish(job(), report(), false));
            assertEquals(1, fixture.posts);
            assertEquals(1, fixture.patches);
            assertTrue(fixture.comments.getFirst().get("body").toString().contains("Outdated"));
        }
    }

    private static final class Api implements AutoCloseable {
        final HttpServer server;
        final List<Map<String, Object>> comments = new ArrayList<>();
        int posts, patches;
        boolean failAfterCreate, changed, changeAfterWrite;

        Api() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/",
                    exchange -> {
                        Object response;
                        int status = 200;
                        String method = exchange.getRequestMethod();
                        if (exchange.getRequestURI().getPath().contains("/pulls/")) {
                            response =
                                    Map.of(
                                            "state",
                                            "open",
                                            "draft",
                                            false,
                                            "head",
                                            Map.of(
                                                    "sha",
                                                    changed ? "c".repeat(40) : GitHubFixture.HEAD),
                                            "base",
                                            Map.of("sha", GitHubFixture.BASE, "ref", "main"));
                        } else if (method.equals("GET")) response = comments;
                        else {
                            var request =
                                    Json.object(
                                            new String(
                                                    exchange.getRequestBody().readAllBytes(),
                                                    java.nio.charset.StandardCharsets.UTF_8));
                            if (method.equals("POST")) {
                                posts++;
                                comments.add(
                                        new HashMap<>(
                                                Map.of(
                                                        "id",
                                                        77L,
                                                        "user",
                                                        Map.of("login", "poc[bot]"),
                                                        "body",
                                                        request.get("body"))));
                                status = failAfterCreate ? 500 : 201;
                                if (changeAfterWrite) changed = true;
                            } else {
                                patches++;
                                comments.getLast().put("body", request.get("body"));
                            }
                            response = Map.of("id", 77);
                        }
                        byte[] bytes =
                                Json.write(response)
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(status, bytes.length);
                        try (var output = exchange.getResponseBody()) {
                            output.write(bytes);
                        }
                    });
            server.start();
        }

        GitHubApiClient access() {
            return new GitHubApiClient(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                    new GitHubApiClient.Credential() {
                        @Override
                        public String token(String repository) {
                            return "synthetic";
                        }

                        @Override
                        public String actor() {
                            return "poc[bot]";
                        }
                    });
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
