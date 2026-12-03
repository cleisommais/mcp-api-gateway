package com.prreview.agent.provider;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ModelGeneration;
import com.prreview.domain.port.ReviewModel;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingType;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Direct native inference API; MCP is used separately for repository tools. */
public final class OllamaModelClient implements ReviewModel {
    private static final Pattern CONTEXT_OVERFLOW = Pattern.compile(
            "^request \\((\\d+) tokens\\) exceeds the available context size \\((\\d+) tokens\\), try increasing it$",
            Pattern.CASE_INSENSITIVE);

    public static final class IncompleteGeneration extends ReviewModel.IncompleteGeneration {
        public final long durationMillis, promptTokens, outputTokens;
        public final Long loadMillis;

        IncompleteGeneration(long durationMillis, long promptTokens, long outputTokens, Long loadMillis) {
            super("Incomplete model generation");
            this.durationMillis = durationMillis;
            this.promptTokens = promptTokens;
            this.outputTokens = outputTokens;
            this.loadMillis = loadMillis;
        }
    }

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final URI base;
    private final String model;
    private final int context;
    private final Duration timeout;
    private Object thinking;
    private final Object requestedThinking;
    private final int outputTokens;
    private boolean schemaInPrompt = true;
    private boolean validatedGptOssTokenizer;
    private long fallbackTemplateBytes = 1024;
    private long deadlineNanos = Long.MAX_VALUE;

    public OllamaModelClient(URI base, String model, int context, Duration timeout) {
        this(base, model, context, timeout, false, 1536);
    }

    public OllamaModelClient(
            URI base,
            String model,
            int context,
            Duration timeout,
            Object thinking,
            int outputTokens) {
        if (!List.of("http", "https").contains(base.getScheme())
                || base.getHost() == null
                || base.getUserInfo() != null
                || base.getQuery() != null
                || base.getFragment() != null) {
            throw new IllegalArgumentException(
                    "Expected an Ollama HTTP endpoint without credentials");
        }
        if (context < 4096 || context > 32768)
            throw new IllegalArgumentException("Context must be 4096..32768");
        if (timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("Timeout must be positive");
        if (outputTokens < 128 || outputTokens > 16384 || outputTokens > context - 1000)
            throw new IllegalArgumentException("Invalid output budget");
        if (!(thinking instanceof Boolean)
                && !(thinking instanceof String level
                        && List.of("low", "medium", "high").contains(level))) {
            throw new IllegalArgumentException(
                    "Thinking must be true, false, low, medium, or high");
        }
        this.base = base;
        this.model = model;
        this.context = context;
        this.timeout = timeout;
        this.thinking = thinking;
        this.requestedThinking = thinking;
        this.outputTokens = outputTokens;
    }

    public Map<String, Object> metadata() throws Exception {
        var version = request("api/version", null);
        var show = request("api/show", Map.of("model", model));
        if (show.get("model_info") instanceof Map<?, ?> info
                && info.get("general.architecture") instanceof String architecture
                && info.get(architecture + ".context_length") instanceof Number nativeContext
                && context > nativeContext.longValue())
            throw new IllegalArgumentException("Requested context exceeds this model's advertised context limit");
        Object supportedThinking = show.get("thinking") == null ? Map.of() : show.get("thinking");
        thinking = resolveThinking(thinking, show);
        var tags = request("api/tags", null);
        String digest =
                Json.list(tags.get("models")).stream()
                        .map(Json::map)
                        .filter(entry -> model.equals(entry.get("name")))
                        .map(entry -> String.valueOf(entry.get("digest")))
                        .findFirst()
                        .orElse("unknown");
        var modelInfo = Json.map(show.getOrDefault("model_info", Map.of()));
        validatedGptOssTokenizer =
                "0.40.16".equals(version.get("version"))
                        && java.util.Set.of(
                                "a0b38d0b19f7c5dd3589e5e6598edfed41c81969d73f9e4774011c1328e9dad8",
                                "f38aa0c53da5f8c49d08c43a99df24ff53167fe68e24664a7777288e7656fdfe").contains(digest)
                        && "gpt-oss".equals(modelInfo.get("general.architecture"))
                        && "gpt-4o".equals(modelInfo.get("tokenizer.ggml.pre"));
        if (show.get("template") instanceof String template)
            fallbackTemplateBytes = Math.max(1024,
                    template.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        var metadata = new java.util.LinkedHashMap<String, Object>(Map.of(
                "runtime",
                version.get("version"),
                "model",
                model,
                "digest",
                digest,
                "details",
                show.getOrDefault("details", Map.of()),
                "contextRequested",
                context,
                "thinking",
                thinking,
                "outputTokenBudget",
                outputTokens,
                "capabilities",
                show.getOrDefault("capabilities", List.of()),
                "supportedThinking",
                supportedThinking,
                "structuredOutput",
                "canonical-json-schema"));
        metadata.put("thinkingRequested", requestedThinking);
        metadata.put("schemaInPrompt", schemaInPrompt);
        metadata.put("modelContextLimit", show.getOrDefault("model_info", Map.of()));
        metadata.put("tokenEstimator", validatedGptOssTokenizer
                ? "gpt-oss-o200k-pinned-v1" : "unsupported-model-byte-fallback");
        return metadata;
    }

    @Override
    public ModelGeneration generate(String system, String input, Map<String, Object> schema)
            throws Exception {
        var payload = chatPayload(system, input, schema);
        if (!budget(payload).fits())
            throw new ReviewModel.RequestTooLarge();
        var response = request("api/chat", payload);
        if (!Boolean.TRUE.equals(response.get("done"))
                || "length".equals(response.get("done_reason"))) {
            throw new IncompleteGeneration(
                    number(response, "total_duration") / 1_000_000,
                    number(response, "prompt_eval_count"),
                    number(response, "eval_count"),
                    loadMillis(response));
        }
        return new ModelGeneration(
                Json.text(Json.map(response.get("message")), "content"),
                number(response, "total_duration") / 1_000_000,
                number(response, "prompt_eval_count"),
                number(response, "eval_count"),
                loadMillis(response));
    }

    @Override
    public InputBudget inputBudget(String system, String input, Map<String, Object> schema)
            throws Exception {
        return budget(chatPayload(system, input, schema));
    }

    private InputBudget budget(Map<String, Object> payload) throws Exception {
        long bytes = Json.write(payload).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        long estimatedTokens;
        if (validatedGptOssTokenizer) {
            var encoding = GptOssEncoding.ENCODING;
            estimatedTokens = 512L + encoding.countTokensOrdinary(Json.write(payload.get("format")));
            for (Object value : Json.list(payload.get("messages")))
                estimatedTokens += encoding.countTokensOrdinary(Json.text(Json.map(value), "content"));
        } else {
            estimatedTokens = bytes + fallbackTemplateBytes;
        }
        return new InputBudget(context, outputTokens, 1024, estimatedTokens, bytes);
    }

    private static final class GptOssEncoding {
        private static final com.knuddels.jtokkit.api.Encoding ENCODING =
                Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
    }

    private Map<String, Object> chatPayload(String system, String input, Map<String, Object> schema)
            throws Exception {
        Object orderedSchema = canonical(schema);
        return Map.of(
                "model", model, "stream", false, "think", thinking, "truncate", false,
                "messages", List.of(
                        Map.of("role", "system", "content",
                                schemaInPrompt ? system + "\nRequired output JSON schema:\n" + Json.write(orderedSchema) : system),
                        Map.of("role", "user", "content", input)),
                "format", orderedSchema,
                "options", Map.of("temperature", 0, "num_ctx", context, "num_predict", outputTokens));
    }

    public OllamaModelClient withOutputTokens(int tokens) {
        var copy = new OllamaModelClient(base, model, context, timeout, thinking, tokens)
                .schemaInPrompt(schemaInPrompt).deadline(deadlineNanos);
        copy.validatedGptOssTokenizer = validatedGptOssTokenizer;
        copy.fallbackTemplateBytes = fallbackTemplateBytes;
        return copy;
    }

    public OllamaModelClient schemaInPrompt(boolean enabled) { schemaInPrompt = enabled; return this; }

    public OllamaModelClient deadline(long nanos) { deadlineNanos = nanos; return this; }

    private static Long loadMillis(Map<String, Object> response) {
        Object value = response.get("load_duration");
        return value instanceof Number duration && duration.longValue() >= 0
                ? duration.longValue() / 1_000_000 : null;
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            var sorted = new java.util.TreeMap<String, Object>();
            for (var entry : map.entrySet()) sorted.put(String.valueOf(entry.getKey()), canonical(entry.getValue()));
            return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(OllamaModelClient::canonical).toList();
        return value;
    }

    public boolean probeTools() throws Exception {
        var schema =
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "path",
                                Map.of(
                                        "type",
                                        "string",
                                        "enum",
                                        List.of("src/demo/ArrayTotals.java"))),
                        "required",
                        List.of("path"),
                        "additionalProperties",
                        false);
        var result =
                request(
                        "api/chat",
                        Map.of(
                                "model",
                                model,
                                "stream",
                                false,
                                "think",
                                false,
                                "messages",
                                List.of(
                                        Map.of(
                                                "role",
                                                "user",
                                                "content",
                                                "Call read_file exactly once with path"
                                                    + " src/demo/ArrayTotals.java. Do not answer"
                                                    + " directly.")),
                                "tools",
                                List.of(
                                        Map.of(
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        "read_file",
                                                        "description",
                                                        "Read the named fixture file",
                                                        "parameters",
                                                        schema))),
                                "options",
                                Map.of("temperature", 0, "num_ctx", context, "num_predict", 256)));
        var message = Json.map(result.get("message"));
        var calls = Json.list(message.getOrDefault("tool_calls", List.of()));
        if (calls.size() != 1) return false;
        var function = Json.map(Json.map(calls.getFirst()).get("function"));
        return "read_file".equals(function.get("name"))
                && Map.of("path", "src/demo/ArrayTotals.java").equals(function.get("arguments"));
    }

    private Map<String, Object> request(String path, Object payload) throws Exception {
        var builder = HttpRequest.newBuilder(base.resolve(path)).timeout(timeout);
        if (payload == null) builder.GET();
        else
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(payload)));
        long remaining = deadlineNanos == Long.MAX_VALUE ? timeout.toNanos() : Math.min(timeout.toNanos(), deadlineNanos - System.nanoTime());
        if (remaining <= 0) throw new java.net.http.HttpTimeoutException("Review deadline exhausted before HTTP request");
        var response = com.prreview.common.json.BoundedHttp.send(http, builder.build(), Duration.ofNanos(remaining), 256_000);
        String body = new String(response.body(), java.nio.charset.StandardCharsets.UTF_8);
        if (response.statusCode() != 200) {
            String error = providerError(body);
            ContextOverflow overflow = response.statusCode() == 400 ? contextOverflow(error) : null;
            if (overflow != null)
                throw new ReviewModel.RequestTooLarge(
                        "Ollama HTTP 400: " + error,
                        error,
                        overflow.requestedTokens(),
                        overflow.availableTokens());
            String detail = error == null ? body : error;
            if (!detail.isBlank()) detail = "; " + detail.substring(0, Math.min(detail.length(), 2048));
            throw new IOException("Ollama HTTP " + response.statusCode() + detail);
        }
        return Json.object(body);
    }

    private record ContextOverflow(Long requestedTokens, Long availableTokens) {}

    private static String providerError(String body) {
        try {
            Map<String, Object> errorBody = Json.object(body);
            if (errorBody == null) return null;
            Object value = errorBody.get("error");
            return value instanceof String text && !text.isBlank() ? text.trim() : null;
        } catch (IOException | ClassCastException | IllegalArgumentException malformed) {
            return null;
        }
    }

    private static ContextOverflow contextOverflow(String error) {
        if (error == null) return null;
        Matcher actualFormat = CONTEXT_OVERFLOW.matcher(error.trim());
        if (actualFormat.matches())
            return new ContextOverflow(tokenCount(actualFormat.group(1)), tokenCount(actualFormat.group(2)));
        String normalized = error.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (normalized.equals("input length exceeds the context length")
                || normalized.equals("the input length exceeds the context length"))
            return new ContextOverflow(null, null);
        return null;
    }

    private static Long tokenCount(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException tooLarge) {
            return null;
        }
    }

    private static long number(Map<String, Object> value, String key) {
        return value.get(key) instanceof Number number ? number.longValue() : 0;
    }

    @Override
    public String name() {
        return model;
    }

    public static Object parseThinking(String value) {
        return switch (value) {
            case "true" -> true;
            case "false" -> false;
            case "low", "medium", "high" -> value;
            default ->
                    throw new IllegalArgumentException(
                            "Thinking must be true, false, low, medium, or high");
        };
    }

    /** Resolve a requested intent against captured runtime capabilities, never a model-name guess. */
    public static Object resolveThinking(Object requested, Map<String, Object> show) {
        if (show.get("thinking") instanceof Map<?, ?> metadata
                && metadata.get("values") instanceof List<?> values && !values.isEmpty()) {
            if (values.contains(requested)) return requested;
            if (values.contains(false)) return values.contains(true) && !Boolean.FALSE.equals(requested);
            if (values.contains("low") && Boolean.FALSE.equals(requested)) return "low";
            if (Boolean.TRUE.equals(requested) && values.contains(metadata.get("default"))) return metadata.get("default");
            throw new IllegalArgumentException("Unsupported thinking setting for advertised model capabilities");
        }
        // Legacy thinking runtimes have no values; preserve their explicit controls. No capability = no thinking.
        return Json.list(show.getOrDefault("capabilities", List.of())).contains("thinking") ? requested : false;
    }
}
