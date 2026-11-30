package com.prreview.mcp.client;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.PinnedFileExcerpt;
import com.prreview.domain.port.ChangeSource;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpSchema;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Agent-side MCP client. No direct GitHub transport is created in gateway mode. */
public final class GatewayMcpClient implements ChangeSource {
    private final McpSyncClient client;
    private final String jobId;
    private String serverAlias = "unresolved";
    private final String repository;
    private final int number;
    private final String platform;
    private final URI endpoint;
    private final String secret;
    private McpSyncClient excerptClient;
    private boolean excerptUnavailable;
    private McpSyncClient proofClient;
    private boolean proofUnavailable;
    private McpSyncClient searchClient;
    private boolean searchUnavailable;
    private ChangeSnapshot pinned;

    public GatewayMcpClient(URI endpoint, String secret, String repository, int number) {
        this(endpoint, secret, repository, number, UUID.randomUUID());
    }

    public GatewayMcpClient(
            URI endpoint, String secret, String repository, int number, UUID jobId) {
        this(endpoint, secret, "github", repository, number, jobId);
    }

    public GatewayMcpClient(
            URI endpoint,
            String secret,
            String platform,
            String repository,
            int number,
            UUID jobId) {
        if (!Set.of("github", "gitlab", "bitbucket").contains(platform))
            throw new IllegalArgumentException("Unsupported review platform");
        this.platform = platform;
        this.endpoint = endpoint;
        this.secret = secret;
        this.jobId = jobId.toString();
        if (!Set.of("http", "https").contains(endpoint.getScheme())
                || endpoint.getHost() == null
                || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null
                || endpoint.getFragment() != null
                || secret == null
                || secret.length() < 32)
            throw new IllegalArgumentException("Expected gateway URL and lab credential");
        this.repository = repository;
        this.number = number;
        var transport =
                HttpClientStreamableHttpTransport.builder(endpoint.toString())
                        .endpoint("/mcp")
                        .requestBuilder(
                                HttpRequest.newBuilder()
                                        .header("Authorization", "Bearer " + secret))
                        .build();
        client =
                McpClient.sync(transport)
                        .initializationTimeout(Duration.ofSeconds(15))
                        .requestTimeout(Duration.ofMinutes(3))
                        .build();
        try {
            var initialized = client.initialize();
            if (!"review-mcp-gateway".equals(initialized.serverInfo().name())
                    || !"0.3.0".equals(initialized.serverInfo().version())
                    || !"2025-11-25".equals(initialized.protocolVersion())) {
                throw new IllegalStateException("Unexpected gateway profile or catalog");
            }
            var catalog =
                    client.listTools().tools().stream()
                            .map(McpSchema.Tool::name)
                            .collect(Collectors.toSet());
            if (!com.prreview.mcpgateway.config.ReviewToolCatalog.schemas()
                            .keySet()
                            .containsAll(catalog)
                    || !catalog.containsAll(
                            com.prreview.mcpgateway.config.ReviewToolCatalog.schemas(
                                            Set.of(platform))
                                    .keySet())) {
                throw new IllegalStateException("Unexpected gateway catalog");
            }
        } catch (RuntimeException error) {
            client.closeGracefully();
            throw error;
        }
    }

    @Override
    public ChangeSnapshot snapshot() throws Exception {
        if (pinned == null) {
            var data =
                    new LinkedHashMap<>(
                            Json.map(call(platform + ".get_change_snapshot", scope(false))));
            if (data.get("_gateway") instanceof Map<?, ?>)
                serverAlias = Json.text(Json.map(data.remove("_gateway")), "server");
            pinned = Json.read(Json.write(data), new TypeRef<>() {});
            if (!platform.equals(pinned.platform())
                    || !repository.equals(pinned.repository())
                    || number != pinned.number()) {
                throw new SecurityException("Gateway returned a different resource");
            }
        }
        return pinned;
    }

    @Override
    public String fileAtCommit(String sha, String path) throws Exception {
        var arguments = scope(true);
        arguments.put("sha", sha);
        arguments.put("path", path);
        return Json.text(Json.map(call(platform + ".get_file_at_commit", arguments)), "content");
    }

    @Override
    public PinnedFileExcerpt excerptAtCommit(String sha, String path, int line, int radius)
            throws Exception {
        if (!platform.equals("github")) throw new IOException("Excerpts unavailable");
        if (excerptUnavailable) throw new IOException("Pinned file excerpts unavailable");
        if (excerptClient == null) {
            var transport = HttpClientStreamableHttpTransport.builder(endpoint.toString())
                    .endpoint("/mcp-v2")
                    .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + secret))
                    .build();
            var candidate = McpClient.sync(transport).initializationTimeout(Duration.ofSeconds(15))
                    .requestTimeout(Duration.ofMinutes(3)).build();
            try {
                var profile = candidate.initialize();
                if (!"review-mcp-gateway".equals(profile.serverInfo().name())
                        || !"0.4.0".equals(profile.serverInfo().version())
                        || !"2025-11-25".equals(profile.protocolVersion()))
                    throw new IOException("Unknown excerpt profile");
                var tool = candidate.listTools().tools().stream()
                        .filter(t -> t.name().equals("github.get_file_excerpt")).toList();
                if (tool.size() != 1 || !tool.getFirst().inputSchema().equals(
                        com.prreview.mcpgateway.config.ReviewToolCatalog.schemas(Set.of("github"), true)
                                .get("github.get_file_excerpt")))
                    throw new IOException("Unknown excerpt catalog");
                excerptClient = candidate;
            } catch (Exception error) {
                excerptUnavailable = true;
                candidate.closeGracefully();
                throw new IOException("Pinned file excerpts unavailable", error);
            }
        }
        var args = scope(true);
        args.put("sha", sha);
        args.put("path", path);
        args.put("line", line);
        args.put("radius", radius);
        var response = excerptClient.callTool(McpSchema.CallToolRequest.builder("github.get_file_excerpt")
                .arguments(args).build());
        if (Boolean.TRUE.equals(response.isError()) || response.structuredContent() == null)
            throw new IOException("Pinned file excerpt failed");
        var excerpt = Json.<PinnedFileExcerpt>read(Json.write(response.structuredContent()), new TypeRef<>() {});
        return excerpt.checked(sha, path, line, radius);
    }

    @Override
    public com.prreview.domain.model.PinnedLineProof uniqueLineAtCommit(
            String sha, String path, int line, int originalLine, String literal, String evidence)
            throws Exception {
        if (!platform.equals("github") || proofUnavailable)
            throw new IOException("Pinned line proofs unavailable");
        if (proofClient == null) {
            var transport = HttpClientStreamableHttpTransport.builder(endpoint.toString())
                    .endpoint("/mcp-v3")
                    .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + secret))
                    .build();
            var candidate = McpClient.sync(transport).initializationTimeout(Duration.ofSeconds(15))
                    .requestTimeout(Duration.ofMinutes(3)).build();
            try {
                var profile = candidate.initialize();
                if (!"review-mcp-gateway".equals(profile.serverInfo().name())
                        || !"0.5.0".equals(profile.serverInfo().version())
                        || !"2025-11-25".equals(profile.protocolVersion()))
                    throw new IOException("Unknown line proof profile");
                var tools = candidate.listTools().tools().stream()
                        .filter(t -> t.name().equals("github.check_unique_line")).toList();
                if (tools.size() != 1 || !tools.getFirst().inputSchema().equals(
                        com.prreview.mcpgateway.config.ReviewToolCatalog.schemas(Set.of("github"), true, true)
                                .get("github.check_unique_line")))
                    throw new IOException("Unknown line proof catalog");
                proofClient = candidate;
            } catch (Exception error) {
                proofUnavailable = true;
                candidate.closeGracefully();
                throw new IOException("Pinned line proofs unavailable", error);
            }
        }
        var args = scope(true);
        args.put("sha", sha);
        args.put("path", path);
        args.put("line", line);
        args.put("originalLine", originalLine);
        args.put("literal", literal);
        args.put("evidence", evidence);
        if (Json.write(args).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 120_000)
            throw new IOException("Pinned line proof request exceeds limit");
        var response = proofClient.callTool(McpSchema.CallToolRequest.builder("github.check_unique_line")
                .arguments(args).build());
        if (Boolean.TRUE.equals(response.isError()) || response.structuredContent() == null)
            throw new IOException("Pinned line proof failed");
        com.prreview.domain.model.PinnedLineProof proof = Json.read(
                Json.write(response.structuredContent()), new TypeRef<>() {});
        return proof.checked(sha, path, line, originalLine);
    }

    private McpSyncClient search() throws IOException {
        if (!platform.equals("github") || searchUnavailable)
            throw new IOException("Pinned search unavailable");
        if (searchClient == null) {
            var transport = HttpClientStreamableHttpTransport.builder(endpoint.toString())
                    .endpoint("/mcp-v4")
                    .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + secret))
                    .build();
            var candidate = McpClient.sync(transport).initializationTimeout(Duration.ofSeconds(15))
                    .requestTimeout(Duration.ofMinutes(3)).build();
            try {
                var profile = candidate.initialize();
                if (!"review-mcp-gateway".equals(profile.serverInfo().name())
                        || !"0.6.0".equals(profile.serverInfo().version())
                        || !"2025-11-25".equals(profile.protocolVersion()))
                    throw new IOException("Unknown search profile");
                var expected = com.prreview.mcpgateway.config.ReviewToolCatalog.schemas(
                        Set.of("github"), true, true, true);
                for (String name : java.util.List.of("github.find_lines", "github.search_tree")) {
                    var tools = candidate.listTools().tools().stream()
                            .filter(t -> t.name().equals(name)).toList();
                    if (tools.size() != 1 || !tools.getFirst().inputSchema().equals(expected.get(name)))
                        throw new IOException("Unknown search catalog");
                }
                searchClient = candidate;
            } catch (Exception error) {
                searchUnavailable = true;
                candidate.closeGracefully();
                throw new IOException("Pinned search unavailable", error);
            }
        }
        return searchClient;
    }

    @Override
    public com.prreview.domain.model.PinnedLineMatches findLinesAtCommit(
            String sha, String path, java.util.List<String> literals) throws Exception {
        com.prreview.domain.model.PinnedLineMatches.validateLiterals(literals);
        var args = scope(true);
        args.put("sha", sha);
        args.put("path", path);
        args.put("literals", literals);
        var response = search().callTool(McpSchema.CallToolRequest.builder("github.find_lines")
                .arguments(args).build());
        if (Boolean.TRUE.equals(response.isError()) || response.structuredContent() == null)
            throw new IOException("Pinned line search failed");
        com.prreview.domain.model.PinnedLineMatches matches = Json.read(
                Json.write(response.structuredContent()), new TypeRef<>() {});
        return matches.checked(sha, path, literals);
    }

    @Override
    public com.prreview.domain.model.PinnedTreeMatches searchTreeAtCommit(
            String sha, java.util.List<String> literals) throws Exception {
        com.prreview.domain.model.PinnedLineMatches.validateLiterals(literals);
        var args = scope(true);
        args.put("sha", sha);
        args.put("literals", literals);
        var response = search().callTool(McpSchema.CallToolRequest.builder("github.search_tree")
                .arguments(args).build());
        if (Boolean.TRUE.equals(response.isError()) || response.structuredContent() == null)
            throw new IOException("Pinned tree search failed");
        com.prreview.domain.model.PinnedTreeMatches matches = Json.read(
                Json.write(response.structuredContent()), new TypeRef<>() {});
        return matches.checked(sha, literals);
    }

    @Override
    public boolean isCurrent(ChangeSnapshot snapshot) throws Exception {
        return Boolean.TRUE.equals(
                Json.map(call(platform + ".get_change_state", scope(true))).get("current"));
    }

    public Map<String, Object> trace() {
        return Map.of(
                "mode", "gateway", "jobId", jobId, "server", serverAlias, "protocol", "2025-11-25");
    }

    private LinkedHashMap<String, Object> scope(boolean withSha) {
        var arguments = new LinkedHashMap<String, Object>();
        arguments.put("jobId", jobId);
        arguments.put("repository", repository);
        arguments.put("number", number);
        if (withSha) {
            if (pinned == null) throw new IllegalStateException("Retrieve a snapshot first");
            arguments.put("sha", pinned.headSha());
        }
        return arguments;
    }

    private Object call(String name, Map<String, Object> arguments) throws IOException {
        var result =
                client.callTool(
                        McpSchema.CallToolRequest.builder(name).arguments(arguments).build());
        if (Boolean.TRUE.equals(result.isError()) || result.structuredContent() == null)
            throw new IOException("Gateway call failed: " + result.content());
        return result.structuredContent();
    }

    @Override
    public void close() {
        try {
            if (pinned != null) call(platform + ".close_review", scope(true));
        } catch (Exception error) {
            System.err.println(
                    "Gateway review cleanup failed; restart gateway to release abandoned lab"
                            + " jobs.");
        } finally {
            if (excerptClient != null) excerptClient.closeGracefully();
            if (proofClient != null) proofClient.closeGracefully();
            if (searchClient != null) searchClient.closeGracefully();
            client.closeGracefully();
        }
    }
}
