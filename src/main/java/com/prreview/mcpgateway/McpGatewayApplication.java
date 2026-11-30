package com.prreview.mcpgateway;

import com.prreview.common.concurrent.ConcurrencyGate;
import com.prreview.common.config.SecretReader;
import com.prreview.common.json.Json;
import com.prreview.mcpgateway.config.McpGatewayConfig;
import com.prreview.mcpgateway.config.ReviewToolCatalog;
import com.prreview.mcpgateway.service.McpGatewayService;

import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;

import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.apache.catalina.startup.Tomcat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.function.Consumer;

/** Authenticated Streamable HTTP upstream; controlled stdio subprocesses downstream. */
public final class McpGatewayApplication implements AutoCloseable {
    private final Tomcat tomcat = new Tomcat();
    private final McpSyncServer server;
    private final McpSyncServer serverV2;
    private final McpSyncServer serverV3;
    private final McpSyncServer serverV4;
    private final McpGatewayService service;

    public McpGatewayApplication(
            McpGatewayConfig config,
            String secret,
            int port,
            McpGatewayService.Factory factory,
            Consumer<Map<String, Object>> audit)
            throws Exception {
        if (secret == null || secret.length() < 32)
            throw new IllegalArgumentException("A generated gateway lab token is required");
        var env = System.getenv();
        service =
                new McpGatewayService(
                        config,
                        factory,
                        audit,
                        ConcurrencyGate.setting(env, "PLATFORM_MAX_CONCURRENT", 1, 1, 16),
                        ConcurrencyGate.setting(env, "PLATFORM_MAX_WAITING", 8, 0, 128),
                        java.time.Duration.ofSeconds(
                                ConcurrencyGate.setting(env, "PLATFORM_WAIT_SECONDS", 30, 1, 180)));
        var transport =
                HttpServletStreamableServerTransportProvider.builder().mcpEndpoint("/mcp").build();
        var tools =
                ReviewToolCatalog.schemas(
                                config.servers().stream()
                                        .map(McpGatewayConfig.Registration::platform)
                                        .collect(java.util.stream.Collectors.toSet()))
                        .entrySet()
                        .stream()
                        .map(
                                entry ->
                                        McpServerFeatures.SyncToolSpecification.builder()
                                                .tool(
                                                        McpSchema.Tool.builder(
                                                                        entry.getKey(),
                                                                        entry.getValue())
                                                                .description(
                                                                        "Scoped read-only review"
                                                                                + " operation: "
                                                                                + entry.getKey())
                                                                .build())
                                                .callHandler(
                                                        (exchange, request) -> {
                                                            try {
                                                                var result =
                                                                        service.invoke(
                                                                                config.principal(),
                                                                                request.name(),
                                                                                request
                                                                                        .arguments());
                                                                return McpSchema.CallToolResult
                                                                        .builder()
                                                                        .structuredContent(result)
                                                                        .addTextContent(
                                                                                Json.write(result))
                                                                        .isError(false)
                                                                        .build();
                                                            } catch (Exception error) {
                                                                return McpSchema.CallToolResult
                                                                        .builder()
                                                                        .isError(true)
                                                                        .addTextContent(
                                                                                error
                                                                                                        instanceof
                                                                                                        SecurityException
                                                                                                || error
                                                                                                        instanceof
                                                                                                        com
                                                                                                                .prreview
                                                                                                                .platform
                                                                                                                .github
                                                                                                                .client
                                                                                                                .GitHubApiClient
                                                                                                                .ConfigurationException
                                                                                        ? error
                                                                                                .getMessage()
                                                                                        : "Downstream"
                                                                                              + " operation"
                                                                                              + " failed;"
                                                                                              + " inspect"
                                                                                              + " gateway"
                                                                                              + " audit")
                                                                        .build();
                                                            }
                                                        })
                                                .build())
                        .toList();
        server =
                McpServer.sync(transport)
                        .serverInfo("review-mcp-gateway", "0.3.0")
                        .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                        .tools(tools)
                        .build();
        var transportV2 =
                HttpServletStreamableServerTransportProvider.builder().mcpEndpoint("/mcp-v2").build();
        var toolsV2 = new java.util.ArrayList<>(tools);
        if (config.servers().stream().anyMatch(registration -> registration.platform().equals("github"))) {
            var schema = ReviewToolCatalog.schemas(java.util.Set.of("github"), true)
                    .get("github.get_file_excerpt");
            toolsV2.add(McpServerFeatures.SyncToolSpecification.builder()
                    .tool(McpSchema.Tool.builder("github.get_file_excerpt", schema)
                            .description("Scoped read-only review operation: github.get_file_excerpt").build())
                    .callHandler((exchange, request) -> {
                        try {
                            var result = service.invoke(config.principal(), request.name(), request.arguments());
                            return McpSchema.CallToolResult.builder().structuredContent(result)
                                    .addTextContent(Json.write(result)).isError(false).build();
                        } catch (Exception error) {
                            return McpSchema.CallToolResult.builder().isError(true)
                                    .addTextContent("Downstream operation failed; inspect gateway audit").build();
                        }
                    }).build());
        }
        serverV2 = McpServer.sync(transportV2).serverInfo("review-mcp-gateway", "0.4.0")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .tools(toolsV2).build();
        var transportV3 =
                HttpServletStreamableServerTransportProvider.builder().mcpEndpoint("/mcp-v3").build();
        var toolsV3 = new java.util.ArrayList<>(toolsV2);
        if (config.servers().stream().anyMatch(registration -> registration.platform().equals("github"))) {
            var schema = ReviewToolCatalog.schemas(java.util.Set.of("github"), true, true)
                    .get("github.check_unique_line");
            toolsV3.add(McpServerFeatures.SyncToolSpecification.builder()
                    .tool(McpSchema.Tool.builder("github.check_unique_line", schema)
                            .description("Scoped read-only review operation: github.check_unique_line").build())
                    .callHandler((exchange, request) -> {
                        try {
                            var result = service.invoke(config.principal(), request.name(), request.arguments());
                            return McpSchema.CallToolResult.builder().structuredContent(result)
                                    .addTextContent(Json.write(result)).isError(false).build();
                        } catch (Exception error) {
                            return McpSchema.CallToolResult.builder().isError(true)
                                    .addTextContent("Downstream operation failed; inspect gateway audit").build();
                        }
                    }).build());
        }
        serverV3 = McpServer.sync(transportV3).serverInfo("review-mcp-gateway", "0.5.0")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .tools(toolsV3).build();
        var transportV4 =
                HttpServletStreamableServerTransportProvider.builder().mcpEndpoint("/mcp-v4").build();
        var toolsV4 = new java.util.ArrayList<>(toolsV3);
        if (config.servers().stream().anyMatch(registration -> registration.platform().equals("github"))) {
            for (String name : java.util.List.of("github.find_lines", "github.search_tree")) {
                var schema = ReviewToolCatalog.schemas(java.util.Set.of("github"), true, true, true).get(name);
                toolsV4.add(McpServerFeatures.SyncToolSpecification.builder()
                        .tool(McpSchema.Tool.builder(name, schema)
                                .description("Scoped read-only review operation: " + name).build())
                        .callHandler((exchange, request) -> {
                            try {
                                var result = service.invoke(config.principal(), request.name(), request.arguments());
                                return McpSchema.CallToolResult.builder().structuredContent(result)
                                        .addTextContent(Json.write(result)).isError(false).build();
                            } catch (Exception error) {
                                return McpSchema.CallToolResult.builder().isError(true)
                                        .addTextContent("Downstream operation failed; inspect gateway audit").build();
                            }
                        }).build());
            }
        }
        serverV4 = McpServer.sync(transportV4).serverInfo("review-mcp-gateway", "0.6.0")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .tools(toolsV4).build();
        var directory = Files.createTempDirectory("review-gateway-").toFile();
        tomcat.setBaseDir(directory.getAbsolutePath());
        tomcat.setPort(port);
        tomcat.getConnector();
        var context = tomcat.addContext("", directory.getAbsolutePath());
        var wrapper =
                Tomcat.addServlet(
                        context,
                        "mcp",
                        new HttpServlet() {
                            @Override
                            protected void service(
                                    HttpServletRequest request, HttpServletResponse response)
                                    throws ServletException, IOException {
                                String header = request.getHeader("Authorization");
                                boolean valid =
                                        header != null
                                                && MessageDigest.isEqual(
                                                        ("Bearer " + secret)
                                                                .getBytes(StandardCharsets.UTF_8),
                                                        header.getBytes(StandardCharsets.UTF_8));
                                if (!valid || request.getHeader("Origin") != null) {
                                    audit.accept(
                                            Map.of(
                                                    "principal",
                                                    "anonymous",
                                                    "tool",
                                                    "http",
                                                    "decision",
                                                    "denied",
                                                    "reason",
                                                    "authentication-or-origin"));
                                    response.setStatus(valid ? 403 : 401);
                                    return;
                                }
                                transport.service(
                                        (ServletRequest) request, (ServletResponse) response);
                            }
                        });
        wrapper.setAsyncSupported(true);
        context.addServletMappingDecoded("/mcp", "mcp");
        var wrapperV2 = Tomcat.addServlet(context, "mcp-v2", new HttpServlet() {
            @Override
            protected void service(HttpServletRequest request, HttpServletResponse response)
                    throws ServletException, IOException {
                String header = request.getHeader("Authorization");
                boolean valid = header != null && MessageDigest.isEqual(
                        ("Bearer " + secret).getBytes(StandardCharsets.UTF_8),
                        header.getBytes(StandardCharsets.UTF_8));
                if (!valid || request.getHeader("Origin") != null) {
                    audit.accept(Map.of("principal", "anonymous", "tool", "http",
                            "decision", "denied", "reason", "authentication-or-origin"));
                    response.setStatus(valid ? 403 : 401);
                    return;
                }
                transportV2.service((ServletRequest) request, (ServletResponse) response);
            }
        });
        wrapperV2.setAsyncSupported(true);
        context.addServletMappingDecoded("/mcp-v2", "mcp-v2");
        var wrapperV3 = Tomcat.addServlet(context, "mcp-v3", new HttpServlet() {
            @Override
            protected void service(HttpServletRequest request, HttpServletResponse response)
                    throws ServletException, IOException {
                String header = request.getHeader("Authorization");
                boolean valid = header != null && MessageDigest.isEqual(
                        ("Bearer " + secret).getBytes(StandardCharsets.UTF_8),
                        header.getBytes(StandardCharsets.UTF_8));
                if (!valid || request.getHeader("Origin") != null) {
                    audit.accept(Map.of("principal", "anonymous", "tool", "http",
                            "decision", "denied", "reason", "authentication-or-origin"));
                    response.setStatus(valid ? 403 : 401);
                    return;
                }
                transportV3.service((ServletRequest) request, (ServletResponse) response);
            }
        });
        wrapperV3.setAsyncSupported(true);
        context.addServletMappingDecoded("/mcp-v3", "mcp-v3");
        var wrapperV4 = Tomcat.addServlet(context, "mcp-v4", new HttpServlet() {
            @Override
            protected void service(HttpServletRequest request, HttpServletResponse response)
                    throws ServletException, IOException {
                String header = request.getHeader("Authorization");
                boolean valid = header != null && MessageDigest.isEqual(
                        ("Bearer " + secret).getBytes(StandardCharsets.UTF_8),
                        header.getBytes(StandardCharsets.UTF_8));
                if (!valid || request.getHeader("Origin") != null) {
                    audit.accept(Map.of("principal", "anonymous", "tool", "http",
                            "decision", "denied", "reason", "authentication-or-origin"));
                    response.setStatus(valid ? 403 : 401);
                    return;
                }
                transportV4.service((ServletRequest) request, (ServletResponse) response);
            }
        });
        wrapperV4.setAsyncSupported(true);
        context.addServletMappingDecoded("/mcp-v4", "mcp-v4");
        Tomcat.addServlet(
                context,
                "health",
                new HttpServlet() {
                    @Override
                    protected void doGet(HttpServletRequest request, HttpServletResponse response)
                            throws IOException {
                        response.setContentType("text/plain");
                        response.getWriter().write("ready");
                    }
                });
        context.addServletMappingDecoded("/health", "health");
        tomcat.start();
    }

    public int port() {
        return tomcat.getConnector().getLocalPort();
    }

    @Override
    public void close() {
        serverV2.closeGracefully();
        serverV3.closeGracefully();
        serverV4.closeGracefully();
        server.closeGracefully();
        service.close();
        try {
            tomcat.stop();
            tomcat.destroy();
        } catch (Exception error) {
            throw new IllegalStateException("Gateway shutdown failed", error);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--health".equals(args[0])) {
            var response =
                    java.net.http.HttpClient.newHttpClient()
                            .send(
                                    java.net.http.HttpRequest.newBuilder(
                                                    java.net.URI.create(
                                                            "http://localhost:8080/health"))
                                            .timeout(java.time.Duration.ofSeconds(3))
                                            .GET()
                                            .build(),
                                    java.net.http.HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 200) System.exit(1);
            return;
        }
        var config =
                McpGatewayConfig.read(
                        Path.of(
                                System.getenv()
                                        .getOrDefault("GATEWAY_CONFIG", "/config/gateway.json")));
        var gateway =
                new McpGatewayApplication(
                        config,
                        SecretReader.required("MCP_GATEWAY_TOKEN"),
                        Integer.parseInt(System.getenv().getOrDefault("GATEWAY_PORT", "8080")),
                        McpGatewayService.stdioFactory(),
                        event -> {
                            try {
                                System.out.println(Json.write(event));
                            } catch (IOException error) {
                                throw new IllegalStateException(
                                        "Audit serialization failed", error);
                            }
                        });
        Runtime.getRuntime().addShutdownHook(new Thread(gateway::close));
        gateway.tomcat.getServer().await();
    }
}
