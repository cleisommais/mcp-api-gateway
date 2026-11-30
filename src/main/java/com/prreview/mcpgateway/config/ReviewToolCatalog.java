package com.prreview.mcpgateway.config;

import io.modelcontextprotocol.spec.McpSchema;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** The reviewed downstream contract is pinned independently of discovery. */
public final class ReviewToolCatalog {
    private ReviewToolCatalog() {}
    private static final String LEGACY_FILE_DESCRIPTION =
            "Read a text file from this PR at its pinned head SHA only.";

    static final Map<String, Object> EMPTY =
            Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
    static final Map<String, Object> FILE =
            Map.of(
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
    public static final String EXCERPT_DESCRIPTION =
            "Read a bounded line excerpt from a fully verified pinned changed-file head blob.";
    public static final Map<String, Object> EXCERPT =
            Map.of("type", "object", "additionalProperties", false,
                    "required", List.of("sha", "path", "line", "radius"),
                    "properties", Map.of(
                            "sha", Map.of("type", "string", "pattern", "^[a-f0-9]{40}$"),
                            "path", Map.of("type", "string", "minLength", 1),
                            "line", Map.of("type", "integer", "minimum", 1),
                            "radius", Map.of("type", "integer", "minimum", 0, "maximum", 24)));
    public static final String UNIQUE_LINE_DESCRIPTION =
            "Prove a complete literal line unique in a fully verified pinned changed-file head blob.";
    public static final Map<String, Object> UNIQUE_LINE =
            Map.of("type", "object", "additionalProperties", false,
                    "required", List.of("sha", "path", "line", "originalLine", "literal", "evidence"),
                    "properties", Map.of(
                            "sha", Map.of("type", "string", "pattern", "^[a-f0-9]{40}$"),
                            "path", Map.of("type", "string", "minLength", 1),
                            "line", Map.of("type", "integer", "minimum", 1),
                            "originalLine", Map.of("type", "integer", "minimum", 1),
                            "literal", Map.of("type", "string", "minLength", 1, "maxLength", 16000),
                            "evidence", Map.of("type", "string", "minLength", 1, "maxLength", 16000)));
    public static final String LINE_SEARCH_DESCRIPTION =
            "Find bounded lines containing literals in a fully verified pinned changed-file head blob.";
    public static final Map<String, Object> LINE_SEARCH =
            Map.of("type", "object", "additionalProperties", false,
                    "required", List.of("sha", "path", "literals"),
                    "properties", Map.of(
                            "sha", Map.of("type", "string", "pattern", "^[a-f0-9]{40}$"),
                            "path", Map.of("type", "string", "minLength", 1),
                            "literals", Map.of("type", "array", "minItems", 1, "maxItems", 8,
                                    "items", Map.of("type", "string", "minLength", 3, "maxLength", 200))));
    public static final String TREE_SEARCH_DESCRIPTION =
            "Find bounded snippets containing literals in verified text blobs of the pinned head tree.";
    public static final Map<String, Object> TREE_SEARCH =
            Map.of("type", "object", "additionalProperties", false,
                    "required", List.of("sha", "literals"),
                    "properties", Map.of(
                            "sha", Map.of("type", "string", "pattern", "^[a-f0-9]{40}$"),
                            "literals", Map.of("type", "array", "minItems", 1, "maxItems", 8,
                                    "items", Map.of("type", "string", "minLength", 3, "maxLength", 200))));
    private static final Map<String, String> DESCRIPTIONS =
            Map.of(
                    "get_change_snapshot",
                            "Read metadata and all available file patches, pinning base/head SHAs.",
                    "get_file_at_commit",
                            "Read a text file from this PR at its pinned base or head SHA only.",
                    "get_change_state",
                            "Check whether the pinned base/head/state are still current.");

    public static void validate(List<McpSchema.Tool> tools) {
        validate(tools, false);
    }

    public static void validate(List<McpSchema.Tool> tools, boolean excerpts) {
        validate(tools, excerpts, false);
    }

    public static void validate(List<McpSchema.Tool> tools, boolean excerpts, boolean uniqueLine) {
        validate(tools, excerpts, uniqueLine, false);
    }

    public static void validate(
            List<McpSchema.Tool> tools, boolean excerpts, boolean uniqueLine, boolean lineSearch) {
        if (uniqueLine && !excerpts) throw new IllegalArgumentException("Line proofs require excerpts");
        if (lineSearch && !uniqueLine) throw new IllegalArgumentException("Line search requires line proofs");
        var names = tools.stream()
                        .map(McpSchema.Tool::name)
                        .collect(Collectors.toSet());
        var expectedNames = new java.util.HashSet<>(DESCRIPTIONS.keySet());
        if (excerpts) expectedNames.add("get_file_excerpt");
        if (uniqueLine) expectedNames.add("check_unique_line");
        if (lineSearch) expectedNames.addAll(List.of("find_lines", "search_tree"));
        if (tools.size() != expectedNames.size() || !names.equals(expectedNames)) {
            throw new SecurityException("Downstream catalog changed");
        }
        for (var tool : tools) {
            if (tool.name().equals("search_tree")) {
                if (!TREE_SEARCH.equals(tool.inputSchema()) || !TREE_SEARCH_DESCRIPTION.equals(tool.description()))
                    throw new SecurityException("Downstream tree search catalog changed");
                continue;
            }
            if (tool.name().equals("find_lines")) {
                if (!LINE_SEARCH.equals(tool.inputSchema()) || !LINE_SEARCH_DESCRIPTION.equals(tool.description()))
                    throw new SecurityException("Downstream line search catalog changed");
                continue;
            }
            if (tool.name().equals("check_unique_line")) {
                if (!UNIQUE_LINE.equals(tool.inputSchema()) || !UNIQUE_LINE_DESCRIPTION.equals(tool.description()))
                    throw new SecurityException("Downstream line proof catalog changed");
                continue;
            }
            if (tool.name().equals("get_file_excerpt")) {
                if (!EXCERPT.equals(tool.inputSchema()) || !EXCERPT_DESCRIPTION.equals(tool.description()))
                    throw new SecurityException("Downstream excerpt catalog changed");
                continue;
            }
            var expected = "get_file_at_commit".equals(tool.name()) ? FILE : EMPTY;
            boolean descriptionMatches = DESCRIPTIONS.get(tool.name()).equals(tool.description())
                    || ("get_file_at_commit".equals(tool.name())
                            && LEGACY_FILE_DESCRIPTION.equals(tool.description()));
            if (!expected.equals(tool.inputSchema()) || !descriptionMatches) {
                throw new SecurityException("Downstream schema or description changed");
            }
        }
    }

    public static Map<String, Map<String, Object>> schemas() {
        return schemas(Set.of("github", "gitlab", "bitbucket"));
    }

    public static Map<String, Map<String, Object>> schemas(Set<String> platforms) {
        return schemas(platforms, false);
    }

    public static Map<String, Map<String, Object>> schemas(Set<String> platforms, boolean excerpts) {
        return schemas(platforms, excerpts, false);
    }

    public static Map<String, Map<String, Object>> schemas(
            Set<String> platforms, boolean excerpts, boolean uniqueLine) {
        return schemas(platforms, excerpts, uniqueLine, false);
    }

    public static Map<String, Map<String, Object>> schemas(
            Set<String> platforms, boolean excerpts, boolean uniqueLine, boolean lineSearch) {
        if (uniqueLine && !excerpts) throw new IllegalArgumentException("Line proofs require excerpts");
        if (lineSearch && !uniqueLine) throw new IllegalArgumentException("Line search requires line proofs");
        var identity =
                Map.<String, Object>of(
                        "jobId",
                        Map.of("type", "string", "format", "uuid"),
                        "repository",
                        Map.of("type", "string", "minLength", 3),
                        "number",
                        Map.of("type", "integer", "minimum", 1));
        var result = new LinkedHashMap<String, Map<String, Object>>();
        for (String platform : platforms) {
            if (!Set.of("github", "gitlab", "bitbucket").contains(platform))
                throw new IllegalArgumentException("Unsupported platform");
            for (String operation :
                    List.of(
                            "get_change_snapshot",
                            "get_file_at_commit",
                            "get_change_state",
                            "close_review")) {
                String tool = platform + "." + operation;
                var properties = new LinkedHashMap<>(identity);
                if (!tool.endsWith("get_change_snapshot"))
                    properties.put("sha", FILE_PROPERTIES_SHA());
                if (tool.endsWith("get_file_at_commit"))
                    properties.put("path", Map.of("type", "string", "minLength", 1));
                result.put(
                        tool,
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                properties,
                                "required",
                                List.copyOf(properties.keySet()),
                                "additionalProperties",
                                false));
            }
            if (excerpts && platform.equals("github")) {
                var properties = new LinkedHashMap<>(identity);
                properties.putAll(com.prreview.common.json.Json.map(EXCERPT.get("properties")));
                result.put("github.get_file_excerpt", Map.of(
                        "type", "object", "properties", properties,
                        "required", List.of("jobId", "repository", "number", "sha", "path", "line", "radius"),
                        "additionalProperties", false));
            }
            if (uniqueLine && platform.equals("github")) {
                var properties = new LinkedHashMap<>(identity);
                properties.putAll(com.prreview.common.json.Json.map(UNIQUE_LINE.get("properties")));
                result.put("github.check_unique_line", Map.of(
                        "type", "object", "properties", properties,
                        "required", List.of("jobId", "repository", "number", "sha", "path",
                                "line", "originalLine", "literal", "evidence"),
                        "additionalProperties", false));
            }
            if (lineSearch && platform.equals("github")) {
                var properties = new LinkedHashMap<>(identity);
                properties.putAll(com.prreview.common.json.Json.map(LINE_SEARCH.get("properties")));
                result.put("github.find_lines", Map.of(
                        "type", "object", "properties", properties,
                        "required", List.of("jobId", "repository", "number", "sha", "path", "literals"),
                        "additionalProperties", false));
                var treeProperties = new LinkedHashMap<>(identity);
                treeProperties.putAll(com.prreview.common.json.Json.map(TREE_SEARCH.get("properties")));
                result.put("github.search_tree", Map.of(
                        "type", "object", "properties", treeProperties,
                        "required", List.of("jobId", "repository", "number", "sha", "literals"),
                        "additionalProperties", false));
            }
        }
        return Map.copyOf(result);
    }

    private static Map<String, Object> FILE_PROPERTIES_SHA() {
        return Map.of("type", "string", "pattern", "^[a-f0-9]{40}$");
    }
}
