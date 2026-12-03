package com.prreview.agent.service;

import com.prreview.domain.model.FileChange;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Lightweight relationships between changed files only; these are hints, not dependency proofs. */
final class SemanticBatchPlanner {
    private static final Pattern PACKAGE = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");
    private static final Pattern IMPORT = Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?([\\w.]+)(?:\\.\\*)?\\s*;");
    private static final Pattern MODULE_IMPORT = Pattern.compile(
            "(?m)^[\\t ]*(?:import|export)[\\t ]+(?:(?:[^\\n;{}]*\\{[^{};]*\\}|[^\\n;]*?)\\s+from\\s+)?['\"]([^'\"\\r\\n]+)['\"]");
    private static final Pattern REQUIRE_IMPORT = Pattern.compile(
            "\\brequire\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)");
    private static final Pattern TEMPLATE = Pattern.compile(
            "\\btemplateUrl\\s*:\\s*['\"]([^'\"]+)['\"]");
    private final Map<String, Facts> facts = new HashMap<>();
    private record Facts(
            String path, String name, String qualifiedName, String packageName, String language,
            List<String> imports, List<String> moduleImports) {}

    SemanticBatchPlanner(List<FileChange> files, Map<String, String> heads) {
        for (var file : files) {
            String path = file.path();
            String language = language(path);
            if (language.isEmpty()) continue;
            String name = stem(path);
            String text = heads.get(path);
            if (text == null) {
                var lines = new StringBuilder();
                for (String line : file.patch().split("\n")) {
                    if (line.startsWith("+") && !line.startsWith("+++")) lines.append(line.substring(1)).append('\n');
                    else if (line.startsWith(" ")) lines.append(line.substring(1)).append('\n');
                    if (lines.length() >= 32768) break;
                }
                text = lines.toString();
            }
            var pkg = PACKAGE.matcher(text);
            String packageName = pkg.find() ? pkg.group(1) : "";
            var imports = new ArrayList<String>();
            var matcher = IMPORT.matcher(text);
            while (matcher.find() && imports.size() < 256) imports.add(matcher.group(1));
            var moduleImports = language.equals("javascript") ? moduleImports(text) : List.<String>of();
            facts.put(path, new Facts(path, name, packageName.isEmpty() ? "" : packageName + "." + name,
                    packageName, language, List.copyOf(imports), List.copyOf(moduleImports)));
        }
    }

    static List<String> moduleImports(String text) {
        var imports = new ArrayList<String>();
        for (Pattern pattern : List.of(MODULE_IMPORT, REQUIRE_IMPORT, TEMPLATE)) {
            var matcher = pattern.matcher(text);
            while (matcher.find() && imports.size() < 256) imports.add(matcher.group(1));
        }
        return imports;
    }

    String relationship(String left, String right) {
        var a = facts.get(left);
        var b = facts.get(right);
        if (a == null || b == null) return "";
        if (a.language().equals("java") && b.language().equals("java")
                && ((!a.qualifiedName().isEmpty() && imports(b, a.qualifiedName()))
                || (!b.qualifiedName().isEmpty() && imports(a, b.qualifiedName()))))
            return "heuristic-java-import";
        if (a.language().equals("javascript") && b.language().equals("javascript")
                && (importsFile(a, b) || importsFile(b, a)))
            return "heuristic-js-relative-import";
        if (testName(a.name(), b.name()) || testName(b.name(), a.name()))
            return "heuristic-test-name";
        if (a.language().equals("java") && b.language().equals("java")
                && !a.packageName().isEmpty() && a.packageName().equals(b.packageName()))
            return "heuristic-java-package";
        return "";
    }

    private static boolean imports(Facts source, String target) {
        return source.imports().stream().anyMatch(value -> value.equals(target) || value.startsWith(target + "."));
    }

    private static boolean testName(String test, String subject) {
        String normalizedTest = test.endsWith("Tests") ? test.substring(0, test.length() - 5)
                : test.endsWith("Test") ? test.substring(0, test.length() - 4)
                : test.endsWith(".spec") || test.endsWith(".test")
                        ? test.substring(0, test.length() - 5) : "";
        return normalizedTest.equals(subject);
    }

    private static boolean importsFile(Facts source, Facts target) {
        for (String module : source.moduleImports()) {
            if (!module.startsWith(".")) continue;
            Path parent = Path.of(source.path()).getParent();
            String resolved = (parent == null ? Path.of("") : parent).resolve(module).normalize()
                    .toString().replace('\\', '/');
            String targetIdentity = moduleIdentity(target.path());
            if (!resolved.startsWith("../")
                    && (moduleIdentity(resolved).equals(targetIdentity)
                    || (targetIdentity.endsWith("/index") && moduleIdentity(resolved).equals(
                            targetIdentity.substring(0, targetIdentity.length() - "/index".length())))))
                return true;
        }
        return false;
    }

    private static String moduleIdentity(String path) {
        String normalized = path.replace('\\', '/');
        for (String extension : List.of(".tsx", ".mts", ".cts", ".jsx", ".mjs", ".cjs", ".ts", ".js"))
            if (normalized.endsWith(extension))
                return normalized.substring(0, normalized.length() - extension.length());
        return normalized;
    }

    private static String language(String path) {
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".java")) return "java";
        if (List.of(".ts", ".tsx", ".mts", ".cts", ".js", ".jsx", ".mjs", ".cjs")
                .stream().anyMatch(lower::endsWith)) return "javascript";
        return "";
    }

    private static String stem(String path) {
        String file = path.substring(path.lastIndexOf('/') + 1);
        for (String extension : List.of(".tsx", ".mts", ".cts", ".jsx", ".mjs", ".cjs", ".java", ".ts", ".js"))
            if (file.endsWith(extension)) return file.substring(0, file.length() - extension.length());
        return file;
    }
}
