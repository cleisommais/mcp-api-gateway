package com.prreview.agent.provider;

import static org.junit.jupiter.api.Assertions.*;

import com.prreview.agent.service.ReviewEngine;
import com.prreview.common.json.Json;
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
        assertEquals(Json.write(captured.get()).getBytes(StandardCharsets.UTF_8).length,budget.requestBytes());
    }
    private HttpServer server;

    @AfterEach
    void close() {
        if (server != null) server.stop(0);
    }

    @Test
    void sendsSchemaAndExplicitContextToOnlyConfiguredEndpoint() throws Exception {
        var captured = new AtomicReference<Map<String, Object>>();
        var model = start(captured, 200, "stop");
        var result = model.generate("policy", "data", ReviewEngine.SCHEMA);
        assertEquals("{}", result.content());
        assertEquals(123L, result.loadMillis());
        var request = captured.get();
        assertEquals("fake", request.get("model"));
        assertEquals(false, request.get("stream"));
        assertEquals(false, request.get("think"));
        assertEquals(8192, Json.map(request.get("options")).get("num_ctx"));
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
        assertEquals(Json.write(captured.get()).getBytes(StandardCharsets.UTF_8).length, budget.requestBytes());
        assertEquals(32768, budget.contextTokens());
        assertEquals(4096, budget.outputTokens());
        assertEquals(1024, budget.marginTokens());
        assertTrue(budget.requestBytes() > input.getBytes(StandardCharsets.UTF_8).length
                + system.getBytes(StandardCharsets.UTF_8).length
                + Json.write(ReviewEngine.SCHEMA).getBytes(StandardCharsets.UTF_8).length);

        captured.set(null);
        String historicallyAllowed = "x".repeat(26_172);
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
