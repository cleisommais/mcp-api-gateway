package com.prreview.platform.github.client;

import com.prreview.common.json.Json;
import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.FileChange;
import com.prreview.domain.model.PinnedFileExcerpt;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Read-only adapter; its legacy name predates optional installation authentication. */
public final class GitHubChangeSource {
    private final String repository;
    private final int number;
    private ChangeSnapshot pinned;
    private final GitHubApiClient access;

    public GitHubChangeSource(String repository, int number) {
        this(
                URI.create("https://api.github.com/"),
                repository,
                number,
                GitHubApiClient.environment(repository, false));
    }

    // The alternate base is only injected by local HTTP integration tests.
    public GitHubChangeSource(URI base, String repository, int number) {
        this(base, repository, number, GitHubApiClient.anonymous(base));
    }

    public GitHubChangeSource(URI base, String repository, int number, GitHubApiClient access) {
        if (!repository.matches("[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+")
                || repository.endsWith("/..")
                || repository.endsWith("/.")
                || number < 1) {
            throw new IllegalArgumentException(
                    "Expected owner/repository and a positive PR number");
        }
        this.repository = repository;
        this.number = number;
        this.access = access;
    }

    public ChangeSnapshot snapshot() throws Exception {
        var metadata = metadata();
        String head = sha(Json.map(metadata.get("head")));
        String baseSha = sha(Json.map(metadata.get("base")));
        String headRepository =
                Json.text(Json.map(Json.map(metadata.get("head")).get("repo")), "full_name");
        if (!headRepository.matches("[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+")) {
            throw new IOException("Invalid head repository returned by GitHub");
        }
        int expected = ((Number) metadata.get("changed_files")).intValue();
        var files = new ArrayList<FileChange>();
        var seen = new HashSet<String>();
        boolean reachedEnd = false;
        // GitHub's PR-files endpoint exposes at most 3,000 files. Report the limit explicitly.
        for (int page = 1; page <= 30; page++) {
            var entries =
                    Json.list(
                            get(
                                    "repos/"
                                            + repository
                                            + "/pulls/"
                                            + number
                                            + "/files?per_page=100&page="
                                            + page));
            for (Object entry : entries) {
                var file = Json.map(entry);
                String path = Json.text(file, "filename");
                if (!seen.add(path))
                    throw new IOException("Repeated file during GitHub pagination");
                String patch = file.get("patch") instanceof String text ? text : "";
                int additions = ((Number) file.get("additions")).intValue();
                int deletions = ((Number) file.get("deletions")).intValue();
                boolean complete =
                        !patch.isBlank()
                                && countLines(patch, '+') == additions
                                && countLines(patch, '-') == deletions;
                files.add(
                        new FileChange(
                                path,
                                Json.text(file, "status"),
                                patch,
                                complete,
                                additions,
                                deletions,
                                category(path)));
            }
            if (entries.size() < 100) {
                reachedEnd = true;
                break;
            }
        }
        var after = metadata();
        if (!head.equals(sha(Json.map(after.get("head"))))
                || !baseSha.equals(sha(Json.map(after.get("base"))))
                || !java.util.Objects.equals(
                        Json.map(metadata.get("base")).get("ref"),
                        Json.map(after.get("base")).get("ref"))) {
            throw new IOException(
                    "PR snapshot changed during retrieval; rerun against the new commit");
        }
        pinned =
                new ChangeSnapshot(
                        "github",
                        repository,
                        number,
                        Json.text(metadata, "title"),
                        metadata.get("body") instanceof String body ? body : "",
                        baseSha,
                        head,
                        headRepository,
                        Json.text(after, "state"),
                        expected,
                        reachedEnd && files.size() == expected,
                        List.copyOf(files),
                        Boolean.TRUE.equals(after.get("draft")),
                        Json.map(after.get("base")).get("ref") instanceof String ref ? ref : "");
        return pinned;
    }

    public String fileAtCommit(String requestedSha, String path) throws Exception {
        if (pinned == null || !(pinned.headSha().equals(requestedSha)
                || pinned.baseSha().equals(requestedSha))) {
            throw new IllegalArgumentException("File reads require a pinned base or head SHA");
        }
        String readRepository = pinned.headSha().equals(requestedSha)
                ? pinned.headRepository() : pinned.repository();
        String encoded = encodePath(path);
        var file =
                Json.map(
                        get(
                                "repos/"
                                        + readRepository
                                        + "/contents/"
                                        + encoded
                                        + "?ref="
                                        + requestedSha));
        if (!"file".equals(file.get("type"))
                || !"base64".equals(file.get("encoding"))
                || ((Number) file.get("size")).longValue() > 128_000) {
            throw new IOException(
                    "File is unavailable, not a regular text file, or exceeds the context-read"
                            + " limit");
        }
        byte[] content = Base64.getMimeDecoder().decode(Json.text(file, "content"));
        if (content.length > 128_000)
            throw new IOException("Decoded file exceeds the context-read limit");
        for (byte value : content)
            if (value == 0) throw new IOException("Binary file context is not supported");
        return new String(content, StandardCharsets.UTF_8);
    }

    public PinnedFileExcerpt excerptAtCommit(String sha, String path, int line, int radius)
            throws Exception {
        if (line < 1 || radius < 0 || radius > 24)
            throw new IllegalArgumentException("Invalid excerpt range");
        var result = new ArrayList<PinnedFileExcerpt.Line>();
        String blob = scanPinnedBlob(sha, path, (number, text) -> {
            if (Math.abs((long) line - number) <= radius)
                result.add(new PinnedFileExcerpt.Line(number, text));
        });
        return new PinnedFileExcerpt(sha, path, blob, List.copyOf(result))
                .checked(sha, path, line, radius);
    }

    public com.prreview.domain.model.PinnedLineProof uniqueLineAtCommit(
            String sha, String path, int line, int originalLine, String literal, String evidence)
            throws Exception {
        if (line < 1 || originalLine < 1 || literal == null || evidence == null
                || evidence.isBlank() || !literal.strip().equals(evidence.strip())
                || literal.indexOf('\n') >= 0 || literal.indexOf('\r') >= 0
                || evidence.indexOf('\n') >= 0 || evidence.indexOf('\r') >= 0
                || literal.getBytes(StandardCharsets.UTF_8).length > 16_000
                || evidence.getBytes(StandardCharsets.UTF_8).length > 16_000
                || Json.write(Map.of("sha", sha, "path", path, "line", line,
                        "originalLine", originalLine, "literal", literal, "evidence", evidence))
                        .getBytes(StandardCharsets.UTF_8).length > 120_000)
            throw new IllegalArgumentException("Invalid line proof request");
        int[] matches = {0};
        boolean[] target = {false};
        boolean[] originalPartial = {false};
        String normalizedEvidence = evidence.strip();
        String blob = scanPinnedBlob(sha, path, (number, text) -> {
            if (number == originalLine && !text.strip().equals(normalizedEvidence)
                    && text.contains(normalizedEvidence))
                originalPartial[0] = true;
            if (text.strip().equals(normalizedEvidence)) matches[0]++;
            if (number == line && text.equals(literal)) target[0] = true;
        });
        return new com.prreview.domain.model.PinnedLineProof(sha, path, blob, line, originalLine,
                target[0] && matches[0] == 1 && !originalPartial[0])
                .checked(sha, path, line, originalLine);
    }

    public com.prreview.domain.model.PinnedLineMatches findLinesAtCommit(
            String sha, String path, List<String> literals) throws Exception {
        com.prreview.domain.model.PinnedLineMatches.validateLiterals(literals);
        var matches = new ArrayList<PinnedFileExcerpt.Line>();
        boolean[] truncated = {false};
        String blob = scanPinnedBlob(sha, path, (number, text) -> {
            if (literals.stream().noneMatch(text::contains)) return;
            if (matches.size() >= com.prreview.domain.model.PinnedLineMatches.MAX_MATCHES
                    || text.length() > 16_000) truncated[0] = true;
            else matches.add(new PinnedFileExcerpt.Line(number, text));
        });
        return new com.prreview.domain.model.PinnedLineMatches(sha, path, blob, List.copyOf(literals),
                List.copyOf(matches), truncated[0]).checked(sha, path, literals);
    }

    private java.util.SortedMap<String, List<String>> treeIndex;
    private boolean treeComplete;
    private com.prreview.domain.model.PinnedTreeMatches.SearchScope treeScope;

    /** Searches text blobs of the pinned head tree; every indexed blob is size and SHA-1 verified. */
    public com.prreview.domain.model.PinnedTreeMatches searchTreeAtCommit(String sha, List<String> literals)
            throws Exception {
        com.prreview.domain.model.PinnedLineMatches.validateLiterals(literals);
        if (pinned == null || !pinned.headSha().equals(sha))
            throw new IllegalArgumentException("Tree search requires the pinned head");
        if (treeIndex == null) loadTreeIndex(sha);
        return com.prreview.domain.model.PinnedTreeMatches.search(sha, literals, treeIndex, treeComplete, treeScope);
    }

    private void loadTreeIndex(String sha) throws Exception {
        var tree = Json.map(get("repos/" + pinned.headRepository() + "/git/trees/" + sha + "?recursive=1"));
        boolean complete = !Boolean.TRUE.equals(tree.get("truncated"));
        var index = new java.util.TreeMap<String, List<String>>();
        var exclusions = new ArrayList<com.prreview.domain.model.PinnedTreeMatches.Exclusion>();
        long total = 0;
        for (Object value : Json.list(tree.get("tree"))) {
            var entry = Json.map(value);
            if (!"blob".equals(entry.get("type")) || !(entry.get("path") instanceof String path)
                    || !(entry.get("sha") instanceof String blob) || !blob.matches("[a-f0-9]{40}")
                    || !(entry.get("size") instanceof Integer || entry.get("size") instanceof Long))
                continue;
            long size = ((Number) entry.get("size")).longValue();
            // Binary assets and files above the read limit are outside the search scope by policy.
            if (size > 128_000 || !com.prreview.domain.model.PinnedTreeMatches.searchable(path)) {
                exclusions.add(new com.prreview.domain.model.PinnedTreeMatches.Exclusion(path,
                        size > 128_000 ? "file-size-limit" : "search-policy"));
                continue;
            }
            if (index.size() >= 600 || total + size > 16_000_000) {
                complete = false;
                exclusions.add(new com.prreview.domain.model.PinnedTreeMatches.Exclusion(path, "index-budget"));
                continue;
            }
            try {
                var data = Json.map(get("repos/" + pinned.headRepository() + "/git/blobs/" + blob));
                if (!"base64".equals(data.get("encoding"))) throw new IOException("Unexpected blob encoding");
                byte[] content = Base64.getMimeDecoder().decode(Json.text(data, "content"));
                var digest = java.security.MessageDigest.getInstance("SHA-1");
                digest.update(("blob " + content.length + "\0").getBytes(StandardCharsets.US_ASCII));
                if (content.length != size
                        || !java.util.HexFormat.of().formatHex(digest.digest(content)).equals(blob))
                    throw new IOException("Pinned blob integrity mismatch");
                String text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(content)).toString();
                if (text.indexOf('\0') >= 0) {
                    exclusions.add(new com.prreview.domain.model.PinnedTreeMatches.Exclusion(path, "binary-content"));
                    continue;
                }
                var lines = new ArrayList<String>();
                for (String line : text.split("\n", -1))
                    lines.add(line.endsWith("\r") ? line.substring(0, line.length() - 1) : line);
                index.put(path, List.copyOf(lines));
                total += size;
            } catch (java.nio.charset.CharacterCodingException binary) {
                exclusions.add(new com.prreview.domain.model.PinnedTreeMatches.Exclusion(path, "invalid-utf8"));
            } catch (Exception unavailable) {
                complete = false;
                exclusions.add(new com.prreview.domain.model.PinnedTreeMatches.Exclusion(path, "blob-unavailable-or-invalid"));
            }
        }
        treeIndex = java.util.Collections.unmodifiableSortedMap(index);
        treeComplete = complete && exclusions.isEmpty();
        treeScope = new com.prreview.domain.model.PinnedTreeMatches.SearchScope(complete,
                exclusions.size(), List.copyOf(exclusions.subList(0, Math.min(100, exclusions.size()))), exclusions.size() > 100);
    }

    @FunctionalInterface
    private interface BlobLineConsumer {
        void accept(int number, String text);
    }

    private String scanPinnedBlob(String sha, String path, BlobLineConsumer consumer) throws Exception {
        if (pinned == null || !pinned.headSha().equals(sha)
                || pinned.files().stream().noneMatch(f -> f.path().equals(path)
                        && !"removed".equals(f.status())))
            throw new IllegalArgumentException("Blob scan requires a pinned changed-file head");
        var file = Json.map(get("repos/" + pinned.headRepository() + "/contents/"
                + encodePath(path) + "?ref=" + sha));
        if (!"file".equals(file.get("type")) || !"base64".equals(file.get("encoding"))
                || !(file.get("size") instanceof Integer || file.get("size") instanceof Long)
                || ((Number) file.get("size")).longValue() < 0
                || !(file.get("sha") instanceof String blob) || !blob.matches("[a-f0-9]{40}")
                || !(file.get("content") instanceof String encoded))
            throw new IOException("Pinned blob metadata unavailable");
        long size = ((Number) file.get("size")).longValue();
        var clean = new StringBuilder(encoded.length());
        for (int i = 0; i < encoded.length(); i++) {
            char c = encoded.charAt(i);
            if (c == '\n' || c == '\r') continue;
            if (!(c >= 'A' && c <= 'Z') && !(c >= 'a' && c <= 'z')
                    && !(c >= '0' && c <= '9') && c != '+' && c != '/' && c != '=')
                throw new IOException("Invalid Base64 blob");
            clean.append(c);
        }
        int length = clean.length();
        int padding = length > 0 && clean.charAt(length - 1) == '='
                ? (length > 1 && clean.charAt(length - 2) == '=' ? 2 : 1) : 0;
        if (length % 4 != 0 || clean.indexOf("=") != (padding == 0 ? -1 : length - padding))
            throw new IOException("Invalid Base64 blob");
        if (padding != 0) {
            String tail = clean.substring(length - 4);
            if (!Base64.getEncoder().encodeToString(Base64.getDecoder().decode(tail)).equals(tail))
                throw new IOException("Invalid Base64 padding");
        }
        var digest = java.security.MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + size + "\0").getBytes(StandardCharsets.US_ASCII));
        class CountingInput extends java.io.FilterInputStream {
            long count;
            CountingInput(java.io.InputStream in) { super(in); }
            @Override public int read() throws IOException {
                int value = in.read();
                if (value >= 0) count++;
                return value;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = in.read(b, off, len);
                if (n > 0) count += n;
                return n;
            }
        }
        var bytes = new CountingInput(Base64.getDecoder().wrap(
                new java.io.ByteArrayInputStream(clean.toString().getBytes(StandardCharsets.US_ASCII))));
        var buffer = new StringBuilder();
        int number = 1;
        boolean lastNewline = false;
        try (var reader = new java.io.InputStreamReader(
                new java.security.DigestInputStream(bytes, digest),
                StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT))) {
            int c;
            while ((c = reader.read()) != -1) {
                if (c == 0) throw new IOException("Binary blob not supported");
                if (c == '\n') {
                    String text = buffer.toString();
                    consumer.accept(number,
                            text.endsWith("\r") ? text.substring(0, text.length() - 1) : text);
                    number++;
                    buffer.setLength(0);
                    lastNewline = true;
                } else {
                    if (buffer.length() >= 128_000) throw new IOException("Blob line exceeds limit");
                    buffer.append((char) c);
                    lastNewline = false;
                }
            }
        }
        if (buffer.length() > 0 || lastNewline || number == 1) {
            String text = buffer.toString();
            consumer.accept(number, text.endsWith("\r") ? text.substring(0, text.length() - 1) : text);
        }
        if (bytes.count != size
                || !java.util.HexFormat.of().formatHex(digest.digest()).equals(blob))
            throw new IOException("Pinned blob integrity mismatch");
        return blob;
    }

    public boolean isCurrent() throws Exception {
        if (pinned == null) throw new IllegalStateException("No pinned snapshot");
        var current = metadata();
        return pinned.headSha().equals(sha(Json.map(current.get("head"))))
                && pinned.baseSha().equals(sha(Json.map(current.get("base"))))
                && pinned.state().equals(current.get("state"))
                && pinned.draft() == Boolean.TRUE.equals(current.get("draft"))
                && pinned.baseBranch()
                        .equals(Json.map(current.get("base")).getOrDefault("ref", ""));
    }

    private Map<String, Object> metadata() throws Exception {
        return Json.map(get("repos/" + repository + "/pulls/" + number));
    }

    private Object get(String path) throws Exception {
        String target =
                path.substring("repos/".length()).split("/")[0]
                        + "/"
                        + path.substring("repos/".length()).split("/")[1];
        return access.request(target, "GET", path, null);
    }

    static String encodePath(String path) {
        if (path == null
                || path.isBlank()
                || path.startsWith("/")
                || path.contains("\\")
                || path.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid repository-relative path");
        }
        var result = new ArrayList<String>();
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new IllegalArgumentException("Path traversal is not allowed");
            }
            result.add(URLEncoder.encode(part, StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return String.join("/", result);
    }

    private static String sha(Map<String, Object> ref) {
        String sha = Json.text(ref, "sha");
        if (!sha.matches("[a-f0-9]{40}"))
            throw new IllegalArgumentException("Expected a full immutable SHA");
        return sha;
    }

    private static int countLines(String patch, char prefix) {
        return (int)
                patch.lines().filter(line -> !line.isEmpty() && line.charAt(0) == prefix).count();
    }

    public static String category(String path) {
        if (path.contains("/generated/") || path.endsWith(".lock")) return "generated";
        if (path.toLowerCase().contains("test")) return "test";
        if (path.endsWith(".md") || path.endsWith(".txt")) return "documentation";
        if (path.endsWith(".json") || path.endsWith(".yaml") || path.endsWith(".xml"))
            return "configuration";
        return "code";
    }
}
