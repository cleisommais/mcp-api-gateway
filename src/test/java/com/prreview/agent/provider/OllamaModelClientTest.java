package com.prreview.agent.provider;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.agent.service.ReviewEngine;
import com.prreview.common.json.Json;
import com.prreview.domain.port.ReviewModel;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

public class OllamaModelClientTest {
    @Test
    void tokenBudgetDoesNotUndercountMeasuredDenseSource() throws Exception {
        var digest = new AtomicReference<>("a0b38d0b19f7c5dd3589e5e6598edfed41c81969d73f9e4774011c1328e9dad8");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Object value = switch (exchange.getRequestURI().getPath()) {
                case "/api/version" -> Map.of("version", "0.40.16");
                case "/api/show" -> Map.of("details", Map.of(), "capabilities", List.of("thinking"),
                        "model_info", Map.of("general.architecture", "gpt-oss", "tokenizer.ggml.pre", "gpt-4o"));
                case "/api/tags" -> Map.of("models", List.of(Map.of("name", "gpt-oss:20b", "digest", digest.get())));
                default -> throw new AssertionError("Unexpected provider endpoint");
            };
            byte[] bytes = Json.write(value).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        var client = new OllamaModelClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                "gpt-oss:20b", 32768, Duration.ofSeconds(2), "low", 128).schemaInPrompt(false);
        client.metadata();
        var lines = new java.util.ArrayList<String>();
        for (int i = 0; i < 400; i++) lines.add("    a" + i + "[b" + i + "] = c" + i + "(d" + i + ");");
        var budget = client.inputBudget("You are a Java reviewer.", String.join("\n", lines), ReviewEngine.SCHEMA);
        assertTrue(budget.requestBytes() >= 4881,
                "The provider measured 4,881 prompt tokens for this input");
        assertTrue(budget.requestBytes() < budget.transportBytes());
        assertEquals(budget.requestBytes(), client.withOutputTokens(1024)
                .inputBudget("You are a Java reviewer.", String.join("\n", lines), ReviewEngine.SCHEMA).requestBytes());
        var samples = Map.of(
                "export async function list(id: string) { return api.GET('/items/{id}', { params: { path: { id } } }); }", 110,
                "class Service { int total(int[] values) { int sum = 0; for (int value : values) sum += value; return sum; } }", 113,
                "SELECT id, created_at FROM appointments WHERE tenant_id = $1 AND created_at >= $2 ORDER BY created_at, id LIMIT 100;", 110,
                "<form (submit)=\"save()\"><label for=\"name\">Service</label><input id=\"name\" [value]=\"name()\"><button>Save</button></form>", 116,
                "{\"service\":{\"id\":\"a-42\",\"enabled\":true,\"limits\":[1,2,3],\"nested\":{\"note\":\"quoted \\\"value\\\"\"}}}", 112,
                "{\"openapi\":\"3.1.0\",\"paths\":{\"/services/{id}\":{\"put\":{\"operationId\":\"updateService\",\"parameters\":[{\"name\":\"id\",\"in\":\"path\",\"required\":true,\"schema\":{\"type\":\"string\"}}],\"responses\":{\"200\":{\"description\":\"OK\"}}}}}}", 140,
                "// Usu\u00e1rio: caf\u00e9; \u65e5\u672c\u8a9e; \ud83c\udf3f\nconst mensagem = \"ol\u00e1 \u4e16\u754c\";", 101);
        for (var sample : samples.entrySet())
            assertTrue(client.inputBudget("You are a Java reviewer.", sample.getKey(), ReviewEngine.SCHEMA)
                    .requestBytes() >= sample.getValue(), "Provider token count: " + sample.getValue());
        digest.set("f38aa0c53da5f8c49d08c43a99df24ff53167fe68e24664a7777288e7656fdfe");
        client.metadata();
        assertEquals(budget.requestBytes(),
                client.inputBudget("You are a Java reviewer.", String.join("\n", lines), ReviewEngine.SCHEMA).requestBytes());
        digest.set("unrecognized");
        client.metadata();
        var fallback = client.inputBudget("You are a Java reviewer.", String.join("\n", lines), ReviewEngine.SCHEMA);
        assertTrue(fallback.requestBytes() >= fallback.transportBytes() + 1024);
    }

    @Test void resolvesOnlyAdvertisedThinkingControlsAndValidatesTheNativeContext() throws Exception {
        var named=Map.<String,Object>of("thinking",Map.of("values",List.of("low","medium","high"),"default","medium"));
        assertEquals("low",OllamaModelClient.resolveThinking(false,named));
        assertEquals("medium",OllamaModelClient.resolveThinking(true,named));
        var bool=Map.<String,Object>of("thinking",Map.of("values",List.of(false,true)));
        assertEquals(true,OllamaModelClient.resolveThinking("low",bool));
        assertEquals(false,OllamaModelClient.resolveThinking(false,bool));
        assertEquals(false,OllamaModelClient.resolveThinking("high",Map.of("thinking",Map.of("values",List.of(false)))));
        assertEquals(false,OllamaModelClient.resolveThinking("medium",Map.of("capabilities",List.of("completion"))));
        assertThrows(IllegalArgumentException.class,()->OllamaModelClient.resolveThinking("high",Map.of("thinking",Map.of("values",List.of("minimal")))));
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",e->{
            Object value=e.getRequestURI().getPath().equals("/api/show")
                    ?Map.of("model_info",Map.of("general.architecture","fixture","fixture.context_length",4096))
                    :Map.of("version","fixture");
            var bytes=Json.write(value).getBytes();e.sendResponseHeaders(200,bytes.length);e.getResponseBody().write(bytes);e.close();
        });server.start();
        var tooLarge=new OllamaModelClient(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"),"fixture",8192,Duration.ofSeconds(2));
        assertThrows(IllegalArgumentException.class,tooLarge::metadata);
    }

    @Test void schemaCopyCanBeDisabledWithoutChangingTheNativeFormatOrBudgetAccounting() throws Exception {
        var captured=new AtomicReference<Map<String,Object>>();
        var model=start(captured,200,"stop").schemaInPrompt(false);
        var budget=model.inputBudget("policy","data",ReviewEngine.SCHEMA);
        model.generate("policy","data",ReviewEngine.SCHEMA);
        assertEquals("policy",Json.map(Json.list(captured.get().get("messages")).getFirst()).get("content"));
        assertEquals(ReviewEngine.SCHEMA,captured.get().get("format"));
        assertEquals(Json.write(captured.get()).getBytes(StandardCharsets.UTF_8).length,budget.transportBytes());
        assertTrue(budget.requestBytes() >= budget.transportBytes() + 1024);
    }
    private HttpServer server;

    @AfterEach
    void close() {
        if (server != null) server.stop(0);
    }

    @Test
    void sendsSchemaAndExplicitContextToOnlyConfiguredEndpoint() throws Exception {
        var captured = new AtomicReference<Map<String, Object>>();
        start(captured, 200, "stop");
        var model = new OllamaModelClient(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                "fake", 32768, Duration.ofSeconds(2), false, 8192);
        var result = model.generate("policy", "data", ReviewEngine.SCHEMA);
        assertEquals("{}", result.content());
        assertEquals(123L, result.loadMillis());
        var request = captured.get();
        assertEquals("fake", request.get("model"));
        assertEquals(false, request.get("stream"));
        assertEquals(false, request.get("think"));
        assertEquals(false, request.get("truncate"));
        assertFalse(Json.map(request.get("options")).containsKey("truncate"));
        assertEquals(32768, Json.map(request.get("options")).get("num_ctx"));
        assertEquals(8192, Json.map(request.get("options")).get("num_predict"));
        assertEquals(ReviewEngine.SCHEMA, request.get("format"));
        String system =
                Json.text(Json.map(Json.list(request.get("messages")).getFirst()), "content");
        assertTrue(system.startsWith("policy"));
        assertTrue(
                system.contains(Json.write(request.get("format"))),
                "The prompt must ground field names as well as sending native format constraints");
        assertEquals(java.util.List.of("findings", "summary"),
                new java.util.ArrayList<>(Json.map(Json.map(request.get("format")).get("properties")).keySet()),
                "Schema order must be stable across JVM processes");
    }

    @Test
    void preservesProductionContextAndRoleOutputAllowances() throws Exception {
        var captured = new AtomicReference<Map<String, Object>>();
        start(captured, 200, "stop");
        var primary = new OllamaModelClient(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                "fake", 32768, Duration.ofSeconds(2), false, 8192);
        primary.generate("policy", "primary", ReviewEngine.SCHEMA);
        var primaryRequest = captured.get();
        assertEquals(false, primaryRequest.get("truncate"));
        assertEquals(32768, Json.map(primaryRequest.get("options")).get("num_ctx"));
        assertEquals(8192, Json.map(primaryRequest.get("options")).get("num_predict"));
        assertFalse(Json.map(primaryRequest.get("options")).containsKey("truncate"));

        primary.withOutputTokens(4096).generate("policy", "verifier", ReviewEngine.SCHEMA);
        var verifierRequest = captured.get();
        assertEquals(4096, Json.map(verifierRequest.get("options")).get("num_predict"));
        assertFalse(Json.map(verifierRequest.get("options")).containsKey("truncate"));

        primary.withOutputTokens(12288).generate("policy", "recovery", ReviewEngine.SCHEMA);
        var recoveryRequest = captured.get();
        assertEquals(12288, Json.map(recoveryRequest.get("options")).get("num_predict"));
        assertFalse(Json.map(recoveryRequest.get("options")).containsKey("truncate"));
    }

    @Test
    void budgetsTheActualEscapedRequestIncludingBothSchemaCopiesAndRejectsOversize() throws Exception {
        var captured = new AtomicReference<Map<String, Object>>();
        start(captured, 200, "stop");
        var model = new OllamaModelClient(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                "fake", 32768, Duration.ofSeconds(2), false, 4096);
        String system = "instruction ".repeat(30);
        String input = "é\\\"\n".repeat(200);
        var budget = model.inputBudget(system, input, ReviewEngine.SCHEMA);
        assertTrue(budget.fits());
        model.generate(system, input, ReviewEngine.SCHEMA);
        assertEquals(Json.write(captured.get()).getBytes(StandardCharsets.UTF_8).length, budget.transportBytes());
        assertEquals(32768, budget.contextTokens());
        assertEquals(4096, budget.outputTokens());
        assertEquals(1024, budget.marginTokens());
        assertTrue(budget.transportBytes() > input.getBytes(StandardCharsets.UTF_8).length
                + system.getBytes(StandardCharsets.UTF_8).length
                + Json.write(ReviewEngine.SCHEMA).getBytes(StandardCharsets.UTF_8).length);

        captured.set(null);
        String historicallyAllowed = "x".repeat(80_000);
        var over = model.inputBudget("i".repeat(4_339), historicallyAllowed, ReviewEngine.SCHEMA);
        assertFalse(over.fits());
        assertThrows(java.io.IOException.class,
                () -> model.generate("i".repeat(4_339), historicallyAllowed, ReviewEngine.SCHEMA));
        assertNull(captured.get(), "An oversized request must not reach the provider");
    }

    @Test
    void rejectsTruncatedGeneration() throws Exception {
        var model = start(new AtomicReference<>(), 200, "length");
        var error =
                assertThrows(
                        OllamaModelClient.IncompleteGeneration.class,
                        () -> model.generate("policy", "data", ReviewEngine.SCHEMA));
        assertEquals(12, error.promptTokens);
        assertEquals(4096, error.outputTokens);
        assertEquals(123L, error.loadMillis);
    }

    @Test
    void leavesUnavailableLoadTimeUnknown() throws Exception {
        var model = start(new AtomicReference<>(), 200, "stop", false);
        assertNull(model.generate("policy", "data", ReviewEngine.SCHEMA).loadMillis());
    }

    @Test
    void surfacesUnavailableModelWithoutFallback() throws Exception {
        var model = start(new AtomicReference<>(), 404, "stop");
        assertThrows(
                java.io.IOException.class,
                () -> model.generate("policy", "data", ReviewEngine.SCHEMA));
    }

    @Test
    void enforcesHttpTimeout() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/chat",
                exchange -> {
                    try {
                        Thread.sleep(400);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        var model =
                new OllamaModelClient(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                        "fake",
                        8192,
                        Duration.ofMillis(100));
        assertThrows(
                java.net.http.HttpTimeoutException.class,
                () -> model.generate("policy", "data", ReviewEngine.SCHEMA));
    }

    @Test
    void sendsExplicitReasoningAndOutputBudget() throws Exception {
        var captured = new AtomicReference<Map<String, Object>>();
        start(captured, 200, "stop");
        var model =
                new OllamaModelClient(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                        "fake",
                        8192,
                        Duration.ofSeconds(2),
                        true,
                        4096);
        model.generate("policy", "data", ReviewEngine.SCHEMA);
        assertEquals(true, captured.get().get("think"));
        assertEquals(4096, Json.map(captured.get().get("options")).get("num_predict"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new OllamaModelClient(
                                URI.create("http://localhost/"),
                                "fake",
                                4096,
                                Duration.ofSeconds(2),
                                true,
                                4096));
    }

    @Test
    void supportsNamedReasoningLevelsWithoutSilentlyParsingThemAsFalse() throws Exception {
        var captured = new AtomicReference<Map<String, Object>>();
        start(captured, 200, "stop");
        var model =
                new OllamaModelClient(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                        "fake",
                        8192,
                        Duration.ofSeconds(2),
                        OllamaModelClient.parseThinking("medium"),
                        4096);
        model.generate("policy", "data", ReviewEngine.SCHEMA);
        assertEquals("medium", captured.get().get("think"));
        assertThrows(
                IllegalArgumentException.class, () -> OllamaModelClient.parseThinking("invalid"));
    }

    @Test
    void translatesStructuredContextOverflowIntoAdaptiveRetrySignal() throws Exception {
        var model = startError(400,
                Json.write(Map.of("error", "the input length exceeds the context length")));

        assertThrows(ReviewModel.RequestTooLarge.class,
                () -> model.generate("policy", "data", ReviewEngine.SCHEMA));
    }

    @Test
    void translatesObservedOllamaContextOverflowAndPreservesTokenCountsAndDetails() throws Exception {
        String message =
                "request (40067 tokens) exceeds the available context size (32768 tokens), try increasing it";
        var model = startError(400, Json.write(Map.of("error", message)));

        var error = assertThrows(ReviewModel.RequestTooLarge.class,
                () -> model.generate("policy", "data", ReviewEngine.SCHEMA));
        assertEquals(message, error.providerMessage);
        assertTrue(error.getMessage().contains(message));
        assertEquals(40067L, error.requestedTokens);
        assertEquals(32768L, error.availableTokens);
    }

    @Test
    void parsesVariableRequestedAndAvailableContextCounts() throws Exception {
        var model = startError(400, Json.write(Map.of(
                "error",
                "request (51012 tokens) exceeds the available context size (16384 tokens), try increasing it")));

        var error = assertThrows(ReviewModel.RequestTooLarge.class,
                () -> model.generate("policy", "data", ReviewEngine.SCHEMA));
        assertEquals(51012L, error.requestedTokens);
        assertEquals(16384L, error.availableTokens);
    }

    @Test
    void preservesBothPreviouslyRecognizedContextOverflowMessages() throws Exception {
        for (String message : List.of(
                "input length exceeds the context length",
                "the input length exceeds the context length")) {
            var model = startError(400, Json.write(Map.of("error", message)));
            var error = assertThrows(ReviewModel.RequestTooLarge.class,
                    () -> model.generate("policy", "data", ReviewEngine.SCHEMA));
            assertEquals(message, error.providerMessage);
            assertEquals(null, error.requestedTokens);
            assertEquals(null, error.availableTokens);
            server.stop(0);
            server = null;
        }
    }

    @Test
    void keepsUnrelatedHttp400ErrorsDistinctFromContextOverflow() throws Exception {
        var model = startError(400, Json.write(Map.of("error", "model not found")));

        var error = assertThrows(java.io.IOException.class,
                () -> model.generate("policy", "data", ReviewEngine.SCHEMA));
        assertFalse(error instanceof ReviewModel.RequestTooLarge);
        assertTrue(error.getMessage().contains("model not found"));
    }

    @Test
    void keepsInvalidJsonAndUnrecognizedProviderErrorsAsOrdinaryHttpErrors() throws Exception {
        var model = startError(400, "{not-json");

        var error = assertThrows(java.io.IOException.class,
                () -> model.generate("policy", "data", ReviewEngine.SCHEMA));
        assertFalse(error instanceof ReviewModel.RequestTooLarge);
        assertTrue(error.getMessage().contains("{not-json"));
    }

    private OllamaModelClient startError(int status, String errorBody) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/chat", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] response = errorBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        return new OllamaModelClient(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                "fake", 8192, Duration.ofSeconds(2));
    }

    private OllamaModelClient start(
            AtomicReference<Map<String, Object>> captured, int status, String reason)
            throws Exception {
        return start(captured, status, reason, true);
    }

    private OllamaModelClient start(
            AtomicReference<Map<String, Object>> captured, int status, String reason, boolean includeLoad)
            throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/chat",
                exchange -> {
                    captured.set(
                            Json.object(
                                    new String(
                                            exchange.getRequestBody().readAllBytes(),
                                            StandardCharsets.UTF_8)));
                    var payload = new java.util.LinkedHashMap<>(
                                            Map.of(
                                                    "done",
                                                    true,
                                                    "done_reason",
                                                    reason,
                                                    "message",
                                                    Map.of("content", "{}"),
                                                    "prompt_eval_count",
                                                    12,
                                                    "eval_count",
                                                    4096));
                    if (includeLoad) payload.put("load_duration", 123_000_000);
                    byte[] response = Json.write(payload).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status, response.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(response);
                    }
                });
        server.start();
        return new OllamaModelClient(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
                "fake",
                8192,
                Duration.ofSeconds(2));
    }
}
