package com.prreview.mcp.server.github;

import com.prreview.common.json.Json;
import com.prreview.platform.github.client.GitHubChangeSource;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/** Read-only GitHub adapter, bound to one PR and its administrative credential mode. */
public final class GitHubMcpServer {
    private GitHubMcpServer() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2 && !(args.length == 3
                && java.util.Set.of("--excerpt-v1", "--unique-line-v1", "--line-search-v1").contains(args[2])))
            throw new IllegalArgumentException("Expected repository and PR number");
        var api = new GitHubChangeSource(args[0], Integer.parseInt(args[1]));
        var empty =
                Map.<String, Object>of(
                        "type", "object", "properties", Map.of(), "additionalProperties", false);
        var fileSchema =
                Map.<String, Object>of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "sha", Map.of("type", "string", "pattern", "^[a-f0-9]{40}$"),
                                "path", Map.of("type", "string", "minLength", 1)),
                        "required",
                        List.of("sha", "path"),
                        "additionalProperties",
                        false);
        var tools = new java.util.ArrayList<McpServerFeatures.SyncToolSpecification>();
        tools.add(
                tool("get_file_excerpt",
                        com.prreview.mcpgateway.config.ReviewToolCatalog.EXCERPT_DESCRIPTION,
                        com.prreview.mcpgateway.config.ReviewToolCatalog.EXCERPT,
                        arguments -> {
                            if (!arguments.keySet().equals(java.util.Set.of("sha", "path", "line", "radius")))
                                throw new IllegalArgumentException("Invalid excerpt arguments");
                            return api.excerptAtCommit(Json.text(arguments, "sha"), Json.text(arguments, "path"),
                                    boundedInteger(arguments.get("line"), 1, Integer.MAX_VALUE),
                                    boundedInteger(arguments.get("radius"), 0, 24));
                        }));
        if (args.length == 2) tools.clear();
        if (args.length == 3 && java.util.Set.of("--unique-line-v1", "--line-search-v1").contains(args[2])) {
            tools.add(tool("check_unique_line",
                    com.prreview.mcpgateway.config.ReviewToolCatalog.UNIQUE_LINE_DESCRIPTION,
                    com.prreview.mcpgateway.config.ReviewToolCatalog.UNIQUE_LINE,
                    arguments -> {
                        if (!arguments.keySet().equals(java.util.Set.of(
                                "sha", "path", "line", "originalLine", "literal", "evidence")))
                            throw new IllegalArgumentException("Invalid line proof arguments");
                        return api.uniqueLineAtCommit(Json.text(arguments, "sha"), Json.text(arguments, "path"),
                                boundedInteger(arguments.get("line"), 1, Integer.MAX_VALUE),
                                boundedInteger(arguments.get("originalLine"), 1, Integer.MAX_VALUE),
                                Json.text(arguments, "literal"), Json.text(arguments, "evidence"));
                    }));
        }
        if (args.length == 3 && "--line-search-v1".equals(args[2])) {
            tools.add(tool("find_lines",
                    com.prreview.mcpgateway.config.ReviewToolCatalog.LINE_SEARCH_DESCRIPTION,
                    com.prreview.mcpgateway.config.ReviewToolCatalog.LINE_SEARCH,
                    arguments -> {
                        if (!arguments.keySet().equals(java.util.Set.of("sha", "path", "literals")))
                            throw new IllegalArgumentException("Invalid line search arguments");
                        return api.findLinesAtCommit(Json.text(arguments, "sha"), Json.text(arguments, "path"),
                                com.prreview.domain.model.PinnedLineMatches.literals(arguments.get("literals")));
                    }));
            tools.add(tool("search_tree",
                    com.prreview.mcpgateway.config.ReviewToolCatalog.TREE_SEARCH_DESCRIPTION,
                    com.prreview.mcpgateway.config.ReviewToolCatalog.TREE_SEARCH,
                    arguments -> {
                        if (!arguments.keySet().equals(java.util.Set.of("sha", "literals")))
                            throw new IllegalArgumentException("Invalid tree search arguments");
                        return api.searchTreeAtCommit(Json.text(arguments, "sha"),
                                com.prreview.domain.model.PinnedLineMatches.literals(arguments.get("literals")));
                    }));
        }
        tools.addAll(List.of(
                tool("get_change_snapshot",
                        "Read metadata and all available file patches, pinning base/head SHAs.",
                        empty, arguments -> api.snapshot()),
                tool("get_file_at_commit",
                        "Read a text file from this PR at its pinned base or head SHA only.",
                        fileSchema, arguments -> Map.of("content", api.fileAtCommit(
                                Json.text(arguments, "sha"), Json.text(arguments, "path")))),
                tool("get_change_state", "Check whether the pinned base/head/state are still current.",
                        empty, arguments -> Map.of("current", api.isCurrent()))));
        var server =
                McpServer.sync(new StdioServerTransportProvider(McpJsonDefaults.getMapper()))
                        .serverInfo("github-review", "0.2.0")
                        .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                        .tools(tools)
                        .build();
        Runtime.getRuntime().addShutdownHook(new Thread(server::closeGracefully));
        new CountDownLatch(1).await();
    }

    private static int boundedInteger(Object value, int min, int max) {
        if (!(value instanceof Integer || value instanceof Long)
                || ((Number) value).longValue() < min || ((Number) value).longValue() > max)
            throw new IllegalArgumentException("Invalid excerpt range");
        return ((Number) value).intValue();
    }

    @FunctionalInterface
    private interface Operation {
        Object run(Map<String, Object> arguments) throws Exception;
    }

    private static McpServerFeatures.SyncToolSpecification tool(
            String name, String description, Map<String, Object> schema, Operation operation) {
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(McpSchema.Tool.builder(name, schema).description(description).build())
                .callHandler(
                        (exchange, request) -> {
                            try {
                                Object result = operation.run(request.arguments());
                                return McpSchema.CallToolResult.builder()
                                        .structuredContent(result)
                                        .addTextContent(Json.write(result))
                                        .isError(false)
                                        .build();
                            } catch (Exception error) {
                                return McpSchema.CallToolResult.builder()
                                        .isError(true)
                                        .addTextContent(
                                                error.getMessage() == null
                                                        ? "Read operation failed"
                                                        : error.getMessage())
                                        .build();
                            }
                        })
                .build();
    }
}
