package com.prreview.mcp.client;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.PinnedFileExcerpt;
import com.prreview.domain.port.ChangeSource;
import com.prreview.mcp.server.github.GitHubMcpServer;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpSchema;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public final class StdioMcpClient implements ChangeSource {
    private final McpSyncClient client;
    private final McpSchema.InitializeResult initialized;

    public StdioMcpClient(String repository, int number) {
        this(repository, number, Map.of());
    }

    public StdioMcpClient(String repository, int number, Map<String, String> environment) {
        this("github", repository, number, environment);
    }

    public StdioMcpClient(
            String platform, String repository, int number, Map<String, String> environment) {
        this(platform, repository, number, environment, false);
    }

    public StdioMcpClient(
            String platform, String repository, int number, Map<String, String> environment,
            boolean excerpts) {
        this(platform, repository, number, environment, excerpts, false);
    }

    public StdioMcpClient(
            String platform, String repository, int number, Map<String, String> environment,
            boolean excerpts, boolean uniqueLine) {
        this(platform, repository, number, environment, excerpts, uniqueLine, false);
    }

    public StdioMcpClient(
            String platform, String repository, int number, Map<String, String> environment,
            boolean excerpts, boolean uniqueLine, boolean lineSearch) {
        if (uniqueLine && !excerpts) throw new IllegalArgumentException("Line proofs require excerpts");
        if (lineSearch && !uniqueLine) throw new IllegalArgumentException("Line search requires line proofs");
        if (excerpts && !platform.equals("github"))
            throw new IllegalArgumentException("Excerpts are GitHub-only");
        String mainClass =
                switch (platform) {
                    case "github" -> GitHubMcpServer.class.getName();
                    case "gitlab" -> com.prreview.mcp.server.gitlab.GitLabMcpServer.class.getName();
                    case "bitbucket" ->
                            com.prreview.mcp.server.bitbucket.BitbucketMcpServer.class.getName();
                    default -> throw new IllegalArgumentException("Unsupported review platform");
                };
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var parameters =
                ServerParameters.builder(javaBin)
                        .args(java.util.stream.Stream.concat(
                                java.util.stream.Stream.of(
                                "-Dorg.slf4j.simpleLogger.defaultLogLevel=off",
                                "-cp",
                                System.getProperty(
                                        "surefire.test.class.path",
                                        System.getProperty("java.class.path")),
                                mainClass,
                                repository,
                                Integer.toString(number)),
                                excerpts ? java.util.stream.Stream.of(lineSearch ? "--line-search-v1"
                                                : uniqueLine ? "--unique-line-v1" : "--excerpt-v1")
                                        : java.util.stream.Stream.empty())
                                .toArray(String[]::new))
                        .env(environment)
                        .build();
        var transport =
                new StdioClientTransport(parameters, McpJsonDefaults.getMapper()) {
                    @Override
                    protected ProcessBuilder getProcessBuilder() {
                        var builder = super.getProcessBuilder();
                        // ServerParameters restores only the SDK's small platform environment
                        // allowlist.
                        builder.environment().clear();
                        return builder;
                    }
                };
        client =
                McpClient.sync(transport)
                        .initializationTimeout(Duration.ofSeconds(15))
                        .requestTimeout(Duration.ofMinutes(3))
                        .build();
        try {
            initialized = client.initialize();
            var names =
                    client.listTools().tools().stream()
                            .map(McpSchema.Tool::name)
                            .collect(Collectors.toSet());
            var expected = new java.util.HashSet<>(
                    Set.of("get_change_snapshot", "get_file_at_commit", "get_change_state"));
            if (excerpts) expected.add("get_file_excerpt");
            if (uniqueLine) expected.add("check_unique_line");
            if (lineSearch) expected.addAll(Set.of("find_lines", "search_tree"));
            if (!names.equals(expected)) {
                throw new IllegalStateException("Unexpected MCP catalog");
            }
        } catch (RuntimeException error) {
            client.closeGracefully();
            throw error;
        }
    }

    public McpSchema.InitializeResult initialized() {
        return initialized;
    }

    public java.util.List<McpSchema.Tool> catalog() {
        return client.listTools().tools();
    }

    @Override
    public ChangeSnapshot snapshot() throws Exception {
        return Json.read(Json.write(call("get_change_snapshot", Map.of())), new TypeRef<>() {});
    }

    @Override
    public String fileAtCommit(String sha, String path) throws Exception {
        return Json.text(
                Json.map(call("get_file_at_commit", Map.of("sha", sha, "path", path))), "content");
    }

    @Override
    public PinnedFileExcerpt excerptAtCommit(String sha, String path, int line, int radius)
            throws Exception {
        return Json.read(Json.write(call("get_file_excerpt",
                Map.of("sha", sha, "path", path, "line", line, "radius", radius))), new TypeRef<>() {});
    }

    @Override
    public com.prreview.domain.model.PinnedLineProof uniqueLineAtCommit(
            String sha, String path, int line, int originalLine, String literal, String evidence)
            throws Exception {
        com.prreview.domain.model.PinnedLineProof result = Json.read(Json.write(call("check_unique_line",
                Map.of("sha", sha, "path", path, "line", line, "originalLine", originalLine,
                        "literal", literal, "evidence", evidence))), new TypeRef<>() {});
        return result.checked(sha, path, line, originalLine);
    }

    @Override
    public com.prreview.domain.model.PinnedLineMatches findLinesAtCommit(
            String sha, String path, java.util.List<String> literals) throws Exception {
        com.prreview.domain.model.PinnedLineMatches result = Json.read(Json.write(call("find_lines",
                Map.of("sha", sha, "path", path, "literals", literals))), new TypeRef<>() {});
        return result.checked(sha, path, literals);
    }

    @Override
    public com.prreview.domain.model.PinnedTreeMatches searchTreeAtCommit(
            String sha, java.util.List<String> literals) throws Exception {
        com.prreview.domain.model.PinnedTreeMatches result = Json.read(Json.write(call("search_tree",
                Map.of("sha", sha, "literals", literals))), new TypeRef<>() {});
        return result.checked(sha, literals);
    }

    @Override
    public boolean isCurrent(ChangeSnapshot snapshot) throws Exception {
        return Boolean.TRUE.equals(Json.map(call("get_change_state", Map.of())).get("current"));
    }

    private Object call(String name, Map<String, Object> arguments) throws IOException {
        var result =
                client.callTool(
                        McpSchema.CallToolRequest.builder(name).arguments(arguments).build());
        if (Boolean.TRUE.equals(result.isError()))
            throw new IOException("MCP read failed: " + result.content());
        if (result.structuredContent() == null)
            throw new IOException("Missing structured MCP result");
        return result.structuredContent();
    }

    @Override
    public void close() {
        client.closeGracefully();
    }
}
