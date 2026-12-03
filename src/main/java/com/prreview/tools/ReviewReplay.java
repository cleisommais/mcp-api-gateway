package com.prreview.tools;

import com.prreview.agent.service.ReviewService;
import com.prreview.common.concurrent.ConcurrencyGate;
import com.prreview.common.json.Json;
import com.prreview.domain.model.ChangeSnapshot;
import com.prreview.domain.model.FileChange;
import com.prreview.domain.model.PinnedFileExcerpt;
import com.prreview.domain.model.PinnedLineMatches;
import com.prreview.domain.model.PinnedLineProof;
import com.prreview.domain.port.ChangeSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Offline replay of the real review pipeline against a captured pull-request fixture. It never
 * contacts a repository host or publishes; only the configured local model endpoint is called.
 *
 * <p>Fixture layout: {@code pr.json} and {@code files.json} as returned by the GitHub REST API,
 * plus {@code head/<path>} and {@code base/<path>} file contents at the pinned SHAs.
 */
public final class ReviewReplay {
    private ReviewReplay() {}

    static void validateFrozenSnapshot(List<Path> reportFiles, ChangeSnapshot snapshot) throws IOException {
        for (Path file : reportFiles) {
            var report = Json.object(Files.readString(file));
            if (report.get("repository") != null
                    && !snapshot.repository().equals(String.valueOf(report.get("repository"))))
                throw new IOException("Frozen report repository does not match selected snapshot");
            if (report.get("baseSha") != null
                    && !snapshot.baseSha().equals(String.valueOf(report.get("baseSha"))))
                throw new IOException("Frozen report base SHA does not match selected snapshot");
            if (report.get("headSha") != null
                    && !snapshot.headSha().equals(String.valueOf(report.get("headSha"))))
                throw new IOException("Frozen report head SHA does not match selected snapshot");
            if (report.get("number") != null
                    && ((Number) report.get("number")).intValue() != snapshot.number())
                throw new IOException("Frozen report PR number does not match selected snapshot");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "--initialize-integrity".equals(args[0])) {
            FixtureChangeSource.initializeIntegrity(Path.of(args[1]));
            return;
        }
        if (args.length == 2 && "--validate-integrity".equals(args[0])) {
            Path root = Path.of(args[1]);
            if (!Files.isRegularFile(root.resolve("capture-manifest.json"))
                    || !Files.isRegularFile(root.resolve("capture-integrity-v1.json")))
                throw new IOException("Capture manifest and integrity inventory are required");
            new FixtureChangeSource(root, null);
            return;
        }
        if (args.length < 2 || args.length > 3)
            throw new IllegalArgumentException("Usage: ReviewReplay <fixtureDir> <reportFile> [comma-separated files]");
        var filter = args.length == 3 ? Set.of(args[2].split(",")) : null;
        var source = new FixtureChangeSource(Path.of(args[0]), filter);
        var snapshot = source.snapshot();
        var env = new LinkedHashMap<>(System.getenv());
        if ("true".equals(env.get("EXTERNAL_INFERENCE_ENABLED")))
            throw new SecurityException("Replay is restricted to local inference");
        // A frozen report replays recorded primary proposals so later stages are compared on identical candidates.
        var frozen = env.get("REPLAY_FROZEN_FINDINGS") != null
                ? frozenFindings(java.util.Arrays.stream(env.get("REPLAY_FROZEN_FINDINGS").split(",")).map(Path::of).toList())
                : env.get("REPLAY_FROZEN_REPORT") == null ? null
                : frozenPrimary(Path.of(env.get("REPLAY_FROZEN_REPORT")));
        if (env.get("REPLAY_FROZEN_FINDINGS") != null)
            validateFrozenSnapshot(java.util.Arrays.stream(env.get("REPLAY_FROZEN_FINDINGS").split(",")).map(Path::of).toList(), snapshot);
        else if (env.get("REPLAY_FROZEN_REPORT") != null)
            validateFrozenSnapshot(List.of(Path.of(env.get("REPLAY_FROZEN_REPORT"))), snapshot);
        var service = new ReviewService(env, "github", snapshot.repository(), frozen,
                new ConcurrencyGate(1, 8, Duration.ofMinutes(30)));
        String lookups = env.get("REPLAY_FROZEN_LOOKUPS");
        if (lookups != null) service.replayDiscoveryPlans(recordedPlans(Path.of(lookups)));
        var report = service.review(source);
        var replay = new LinkedHashMap<String, Object>();
        replay.put("fixture", args[0]);
        replay.put("files", snapshot.files().size());
        replay.put("primaryModel", env.getOrDefault("OLLAMA_MODEL", "gpt-oss:20b"));
        replay.put("primaryThink", env.getOrDefault("OLLAMA_THINK", "medium"));
        replay.put("verifierModel", env.getOrDefault("VERIFIER_MODEL", "qwen3:14b"));
        replay.put("frozenPrimary", frozen != null);
        replay.put("coverageScope", args.length == 3 ? "filtered-subset" : "complete-pr");
        replay.put("investigation", env.getOrDefault("REVIEW_INVESTIGATION", "true"));
        replay.put("discoveryPass", env.getOrDefault("REVIEW_DISCOVERY_PASS", "false"));
        replay.put("frozenLookups", lookups != null);
        replay.put("publicationGate", env.getOrDefault("REVIEW_PUBLICATION_GATE", "agreement"));
        report.put("replay", replay);
        Files.createDirectories(Path.of(args[1]).toAbsolutePath().getParent());
        Files.writeString(Path.of(args[1]), Json.write(report));
        var coverage = Json.list(Json.object(Json.write(report)).get("coverage"));
        long analyzed = coverage.stream().filter(item -> "analyzed".equals(Json.map(item).get("status"))).count();
        System.out.println(Json.write(Map.of("repository", snapshot.repository(), "status", report.get("status"),
                "files", coverage.size(), "analyzed", analyzed,
                "candidateOutcomes", report.getOrDefault("candidateOutcomes", Map.of()),
                "findings", Json.list(Json.object(Json.write(report)).get("findings")).size())));
        // ReviewService keeps a non-daemon inference executor for long-running workers.
        System.exit(0);
    }

    /** Lookup plans recorded by an earlier discovery report, keyed by the batch's comma-joined paths. */
    static Map<String, List<Object>> recordedPlans(Path reportFile) throws IOException {
        var plans = new java.util.HashMap<String, List<Object>>();
        var pass = Json.map(Json.object(Files.readString(reportFile)).get("discoveryPass"));
        for (Object value : Json.list(pass.get("batches"))) {
            var batch = Json.map(value);
            if (!(batch.get("plannedRequests") instanceof List<?> requests)) continue;
            var paths = Json.list(batch.get("files")).stream().map(String::valueOf).toList();
            if (plans.put(String.join(",", paths), List.copyOf(requests)) != null)
                throw new IllegalArgumentException("Recorded lookup plans must be unique per batch");
        }
        if (plans.isEmpty()) throw new IllegalArgumentException("The report has no recorded lookup plan");
        return plans;
    }

    /** Returns each recorded primary proposal once per distinct review input, in recorded order per file. */
    static com.prreview.domain.port.ReviewModel frozenPrimary(Path reportFile) throws IOException {
        var report = Json.object(Files.readString(reportFile));
        var recorded = new java.util.HashMap<String, java.util.ArrayDeque<List<Object>>>();
        for (Object value : Json.list(Json.map(report.get("verification")).get("batches"))) {
            var batch = Json.map(value);
            var files = Json.list(batch.get("files"));
            if (files.size() != 1) throw new IllegalArgumentException("Frozen replay requires one file per batch");
            recorded.computeIfAbsent(String.valueOf(files.getFirst()), ignored -> new java.util.ArrayDeque<>())
                    .add(Json.list(batch.getOrDefault("primaryFindings", List.of())));
        }
        var assigned = new java.util.HashMap<String, String>();
        String name = "frozen:" + report.get("model");
        return new com.prreview.domain.port.ReviewModel.TrustedCandidateIdentities() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public com.prreview.domain.model.ModelGeneration generate(
                    String system, String input, Map<String, Object> schema) throws Exception {
                String output = assigned.get(input);
                if (output == null) {
                    var files = Json.list(Json.object(input).get("files"));
                    var queue = recorded.get(Json.text(Json.map(files.getFirst()), "path"));
                    output = Json.write(Map.of("summary", "Recorded primary proposal",
                            "findings", queue == null || queue.isEmpty() ? List.of() : queue.poll()));
                    assigned.put(input, output);
                }
                return new com.prreview.domain.model.ModelGeneration(output, 0, 0, 0);
            }
        };
    }

    /**
     * Replays recorded proposals (accepted and structurally rejected) from single-mode reports into whichever
     * semantic batch carries the cited changed line, so verifier comparisons share identical candidates without
     * forcing one file per batch. Proposals citing a line absent from every supplied patch are not replayed.
     */
    static com.prreview.domain.port.ReviewModel frozenFindings(List<Path> reportFiles) throws IOException {
        var proposals = new ArrayList<Map<String, Object>>();
        var models = new ArrayList<String>();
        var ids = new java.util.HashSet<String>();
        for (Path file : reportFiles) {
            byte[] reportBytes = Files.readAllBytes(file);
            var report = Json.object(new String(reportBytes, StandardCharsets.UTF_8));
            models.add(String.valueOf(report.get("model")));
            var all = new ArrayList<Object>(Json.list(report.getOrDefault("findings", List.of())));
            for (Object rejected : Json.list(report.getOrDefault("rejectedFindings", List.of())))
                all.add(Json.map(rejected).get("candidate"));
            for (int ordinal = 0; ordinal < all.size(); ordinal++) {
                Object value = all.get(ordinal);
                if (!(value instanceof Map<?, ?>))
                    throw new IOException("Frozen candidate is not an object in " + file + " at index " + ordinal);
                var source = Json.map(value);
                var proposal = new LinkedHashMap<String, Object>();
                for (String key : List.of("file", "line", "severity", "claim", "explanation", "evidence",
                        "evidenceSide", "candidateId", "claimType", "claimNature", "originalEvidence",
                        "sourceCoordinates", "repository", "baseSha", "headSha", "batchProvenance",
                        "segmentProvenance", "structuralValidation"))
                    if (source.get(key) != null) proposal.put(key, source.get(key));
                proposal.putIfAbsent("evidenceSide", "head");
                if (!proposal.containsKey("candidateId")) {
                    try {
                        proposal.put("candidateId", HexFormat.of().formatHex(java.security.MessageDigest
                                .getInstance("SHA-256").digest((FixtureChangeSource.sha256(reportBytes) + "\n"
                                        + ordinal + "\n" + Json.write(proposal)).getBytes(StandardCharsets.UTF_8))));
                    } catch (Exception failure) {
                        throw new IOException("Cannot preserve frozen candidate identity", failure);
                    }
                }
                if (!ids.add(String.valueOf(proposal.get("candidateId"))))
                    throw new IOException("Duplicate frozen candidate identity: " + proposal.get("candidateId"));
                proposal.put("originalCandidate", new LinkedHashMap<>(source));
                proposal.put("provenance", Map.of("report", file.toString(), "model",
                        String.valueOf(report.get("model")), "ordinal", ordinal));
                proposals.add(proposal);
            }
        }
        var assigned = new java.util.HashSet<Integer>();
        var outputs = new java.util.HashMap<String, String>();
        String name = "frozen-findings:" + String.join("+", models);
        return new com.prreview.domain.port.ReviewModel.TrustedCandidateIdentities() {
            @Override
            public String name() {
                return name;
            }
            @Override
            public java.util.List<java.util.Map<String, Object>> outstandingCandidates() {
                var outstanding = new ArrayList<Map<String, Object>>();
                for (int index = 0; index < proposals.size(); index++)
                    if (!assigned.contains(index))
                        outstanding.add(proposals.get(index));
                return List.copyOf(outstanding);
            }

            @Override
            public com.prreview.domain.model.ModelGeneration generate(
                    String system, String input, Map<String, Object> schema) throws Exception {
                String output = outputs.get(input);
                if (output == null) {
                    var selected = new ArrayList<Object>();
                    for (Object value : Json.list(Json.object(input).get("files"))) {
                        var entry = Json.map(value);
                        String path = Json.text(entry, "path");
                        var added = Json.map(entry.getOrDefault("addedLines", Map.of()));
                        var removed = Json.map(entry.getOrDefault("removedLines", Map.of()));
                        for (int index = 0; index < proposals.size(); index++) {
                            var proposal = proposals.get(index);
                            var lines = "base".equals(proposal.get("evidenceSide")) ? removed : added;
                            Object evidence = proposal.get("evidence");
                            Object rawActual = lines.get(String.valueOf(proposal.get("line")));
                            String actual = rawActual instanceof String text ? text : null;
                            boolean matches = actual != null && evidence instanceof String text
                                    && proposal.get("line") instanceof Number number
                                    && com.prreview.agent.service.ReviewEngine.evidenceMatches(actual, text, number.intValue());
                            if (!assigned.contains(index) && path.equals(proposal.get("file"))
                                    && actual != null && !matches)
                                proposal.put("replayUnmatchedReason", "evidence-mismatch");
                            if (!assigned.contains(index) && path.equals(proposal.get("file"))
                                    && matches) {
                                assigned.add(index);
                                selected.add(proposal);
                            }
                        }
                    }
                    output = Json.write(Map.of("summary", "Recorded primary proposals", "findings", selected));
                    outputs.put(input, output);
                }
                return new com.prreview.domain.model.ModelGeneration(output, 0, 0, 0);
            }
        };
    }

    static final class FixtureChangeSource implements ChangeSource {
        private final Path root;
        private final ChangeSnapshot snapshot;

        FixtureChangeSource(Path root, Set<String> filter) throws IOException {
            this(root, filter, false);
        }

        private FixtureChangeSource(Path root, Set<String> filter, boolean initializing) throws IOException {
            this.root = root;
            var pr = Json.object(Files.readString(root.resolve("pr.json")));
            var declaredFiles = Json.list(Json.read(Files.readString(root.resolve("files.json")),
                    new io.modelcontextprotocol.json.TypeRef<Object>() {}));
            var allFiles = new ArrayList<FileChange>();
            var files = new ArrayList<FileChange>();
            for (Object value : declaredFiles) {
                var file = Json.map(value);
                String path = Json.text(file, "filename");
                String patch = file.get("patch") instanceof String text ? text : "";
                int additions = ((Number) file.get("additions")).intValue();
                int deletions = ((Number) file.get("deletions")).intValue();
                boolean complete = !patch.isBlank() && count(patch, '+') == additions && count(patch, '-') == deletions;
                var change = new FileChange(path, Json.text(file, "status"), patch, complete, additions, deletions,
                        category(path));
                allFiles.add(change);
                if (filter == null || filter.contains(path)) files.add(change);
            }
            var head = Json.map(pr.get("head"));
            var base = Json.map(pr.get("base"));
            var headRepo = Json.text(Json.map(head.get("repo")), "full_name");
            var baseRepo = Json.text(Json.map(base.get("repo")), "full_name");
            if (baseRepo.isBlank() || !baseRepo.equals(headRepo))
                throw new IOException("Capture repository identity mismatch");
            validateCaptureManifest(root, baseRepo, ((Number) pr.get("number")).intValue(),
                    Json.text(base, "sha"), Json.text(head, "sha"), allFiles, initializing);
            snapshot = new ChangeSnapshot("github", Json.text(Json.map(base.get("repo")), "full_name"),
                    ((Number) pr.get("number")).intValue(), Json.text(pr, "title"),
                    pr.get("body") instanceof String body ? body : "", Json.text(base, "sha"), Json.text(head, "sha"),
                    headRepo, "open", allFiles.size(), filter == null,
                    List.copyOf(files), false, Json.text(base, "ref"));
        }

        private static void validateCaptureManifest(Path root, String repository, int number,
                String baseSha, String headSha, List<FileChange> files, boolean initializing) throws IOException {
            Path manifest = root.resolve("capture-manifest.json");
            if (!Files.isRegularFile(manifest)) {
                Path parent = root.toAbsolutePath().normalize().getParent();
                if (Files.exists(root.resolve("capture-integrity-v1.json"))
                        || (parent != null && parent.getFileName() != null
                                && "captured-prs".equals(parent.getFileName().toString())))
                    throw new IOException("Capture manifest is missing from protected inventory");
                return;
            }
            var declared = Json.object(Files.readString(manifest));
            if (!repository.equals(Json.text(declared, "repository"))
                    || number != ((Number) declared.get("number")).intValue()
                    || !baseSha.equals(Json.text(declared, "baseSha"))
                    || !headSha.equals(Json.text(declared, "headSha")))
                throw new IOException("Capture manifest does not match the pinned pull request");
            if (files.size() != ((Number) declared.get("changedFiles")).intValue())
                throw new IOException("Capture manifest changed-file count does not match files.json");
            long additions = files.stream().mapToInt(FileChange::additions).sum();
            long deletions = files.stream().mapToInt(FileChange::deletions).sum();
            if (additions != ((Number) declared.get("additions")).intValue()
                    || deletions != ((Number) declared.get("deletions")).intValue())
                throw new IOException("Capture manifest diff totals do not match files.json");
            Path reference = root.resolve("capture-integrity-v1.json");
            if (!Files.isRegularFile(reference)) {
                if (!initializing) throw new IOException("Capture integrity inventory is missing");
                return;
            }
            var baseline = Json.object(Files.readString(reference));
            if (!"sha256-local-capture-v1".equals(baseline.get("method"))
                    || !(baseline.get("capturedFiles") instanceof Map<?, ?>))
                throw new IOException("Invalid capture integrity inventory");
            var expected = Json.map(baseline.get("capturedFiles"));
            var actual = capturedIntegrityInventory(root);
            if (!expected.keySet().equals(actual.keySet()))
                throw new IOException("Capture inventory file set changed: missing="
                        + expected.keySet().stream().filter(path -> !actual.containsKey(path)).toList()
                        + ", unexpected=" + actual.keySet().stream().filter(path -> !expected.containsKey(path)).toList());
            for (var entry : expected.entrySet())
                if (!entry.getValue().equals(actual.get(entry.getKey())))
                    throw new IOException("Captured file was modified: " + entry.getKey());
        }

        static void initializeIntegrity(Path root) throws IOException {
            if (Files.exists(root.resolve("capture-integrity-v1.json")))
                throw new java.nio.file.FileAlreadyExistsException(root.resolve("capture-integrity-v1.json").toString());
            if (!Files.isRegularFile(root.resolve("capture-manifest.json")))
                throw new IOException("Capture manifest is required for integrity initialization");
            new FixtureChangeSource(root, null, true);
            var baseline = Map.of("method", "sha256-local-capture-v1",
                    "historicalGitAuthenticity", false, "capturedFiles", capturedIntegrityInventory(root));
            Files.writeString(root.resolve("capture-integrity-v1.json"), Json.write(baseline),
                    java.nio.file.StandardOpenOption.CREATE_NEW);
        }

        private static Map<String, Object> capturedIntegrityInventory(Path root) throws IOException {
            var inventory = new LinkedHashMap<String, Object>();
            addInventory(root, "", inventory);
            Path parent = root.toAbsolutePath().normalize().getParent();
            if (parent != null && parent.getFileName() != null
                    && parent.getFileName().toString().equals("captured-prs")) {
                Path supplemental = parent.getParent().resolve("supplemental").resolve(root.getFileName());
                if (Files.exists(supplemental)) addInventory(supplemental, "@supplemental/", inventory);
            }
            return inventory;
        }

        private static void addInventory(Path root, String prefix,
                Map<String, Object> inventory) throws IOException {
            try (var walk = Files.walk(root)) {
                for (Path file : walk.sorted().toList()) {
                    if (Files.isSymbolicLink(file)) throw new IOException("Symbolic link in capture: " + file);
                    if (!Files.isRegularFile(file) || (prefix.isEmpty()
                            && file.equals(root.resolve("capture-integrity-v1.json")))) continue;
                    String relative = prefix + root.relativize(file).toString().replace('\\', '/');
                    if (inventory.putIfAbsent(relative, sha256(Files.readAllBytes(file))) != null)
                        throw new IOException("Duplicate capture inventory path: " + relative);
                }
            }
        }

        private static String sha256(byte[] content) {
            try {
                return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }

        @Override
        public ChangeSnapshot snapshot() {
            return snapshot;
        }

        private byte[] bytes(String sha, String path) throws IOException {
            String side = snapshot.headSha().equals(sha) ? "head" : snapshot.baseSha().equals(sha) ? "base" : null;
            if (side == null) throw new IllegalArgumentException("File reads require a pinned base or head SHA");
            var file = root.resolve(side).resolve(path).normalize();
            if (!file.startsWith(root.resolve(side)))
                throw new IOException("File is unavailable at the pinned SHA");
            // tree/ holds the unchanged files of the pinned head; head/ holds the changed ones.
            var unchanged = root.resolve("tree").resolve(path).normalize();
            if (!Files.isRegularFile(file) && side.equals("head") && unchanged.startsWith(root.resolve("tree")))
                file = unchanged;
            if (!Files.isRegularFile(file)) throw new IOException("File is unavailable at the pinned SHA");
            return Files.readAllBytes(file);
        }

        @Override
        public String fileAtCommit(String sha, String path) throws Exception {
            byte[] content = bytes(sha, path);
            // Mirrors the platform context-read limit so large files exercise the excerpt paths.
            if (content.length > 128_000)
                throw new IOException("File exceeds the context-read limit");
            return new String(content, StandardCharsets.UTF_8);
        }

        private List<String> headLines(String sha, String path) throws IOException {
            if (!snapshot.headSha().equals(sha) || snapshot.files().stream()
                    .noneMatch(file -> file.path().equals(path) && !"removed".equals(file.status())))
                throw new IllegalArgumentException("Blob scan requires a pinned changed-file head");
            var text = new String(bytes(sha, path), StandardCharsets.UTF_8);
            var lines = new ArrayList<>(List.of(text.split("\n", -1)));
            if (lines.size() > 1 && lines.getLast().isEmpty()) lines.removeLast();
            lines.replaceAll(line -> line.endsWith("\r") ? line.substring(0, line.length() - 1) : line);
            return lines;
        }

        private String blob(String sha, String path) throws Exception {
            byte[] content = bytes(sha, path);
            var digest = java.security.MessageDigest.getInstance("SHA-1");
            digest.update(("blob " + content.length + "\0").getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(digest.digest(content));
        }

        @Override
        public PinnedFileExcerpt excerptAtCommit(String sha, String path, int line, int radius) throws Exception {
            if (line < 1 || radius < 0 || radius > 24) throw new IllegalArgumentException("Invalid excerpt range");
            var lines = headLines(sha, path);
            var result = new ArrayList<PinnedFileExcerpt.Line>();
            for (int number = Math.max(1, line - radius); number <= Math.min(lines.size(), line + radius); number++)
                result.add(new PinnedFileExcerpt.Line(number, lines.get(number - 1)));
            return new PinnedFileExcerpt(sha, path, blob(sha, path), List.copyOf(result)).checked(sha, path, line, radius);
        }

        @Override
        public PinnedLineProof uniqueLineAtCommit(
                String sha, String path, int line, int originalLine, String literal, String evidence) throws Exception {
            var lines = headLines(sha, path);
            String normalized = evidence.strip();
            int matches = 0;
            boolean target = false, partial = false;
            for (int number = 1; number <= lines.size(); number++) {
                String text = lines.get(number - 1);
                if (number == originalLine && !text.strip().equals(normalized) && text.contains(normalized)) partial = true;
                if (text.strip().equals(normalized)) matches++;
                if (number == line && text.equals(literal)) target = true;
            }
            return new PinnedLineProof(sha, path, blob(sha, path), line, originalLine,
                    target && matches == 1 && !partial).checked(sha, path, line, originalLine);
        }

        @Override
        public PinnedLineMatches findLinesAtCommit(String sha, String path, List<String> literals) throws Exception {
            PinnedLineMatches.validateLiterals(literals);
            var lines = headLines(sha, path);
            var matches = new ArrayList<PinnedFileExcerpt.Line>();
            boolean truncated = false;
            for (int number = 1; number <= lines.size(); number++) {
                String text = lines.get(number - 1);
                if (literals.stream().noneMatch(text::contains)) continue;
                if (matches.size() >= PinnedLineMatches.MAX_MATCHES || text.length() > 16_000) truncated = true;
                else matches.add(new PinnedFileExcerpt.Line(number, text));
            }
            return new PinnedLineMatches(sha, path, blob(sha, path), List.copyOf(literals), List.copyOf(matches),
                    truncated).checked(sha, path, literals);
        }

        private java.util.SortedMap<String, List<String>> treeIndex;
        private com.prreview.domain.model.PinnedTreeMatches.SearchScope treeScope;

        @Override
        public com.prreview.domain.model.PinnedTreeMatches searchTreeAtCommit(String sha, List<String> literals)
                throws Exception {
            if (!snapshot.headSha().equals(sha))
                throw new IllegalArgumentException("Tree search requires the pinned head");
            if (treeIndex == null) {
                var index = new java.util.TreeMap<String, List<String>>();
                var excluded = new java.util.ArrayList<com.prreview.domain.model.PinnedTreeMatches.Exclusion>();
                Path captureManifest = root.resolve("capture-manifest.json");
                if (Files.isRegularFile(captureManifest)) {
                    var manifest = Json.object(Files.readString(captureManifest));
                    for (Object value : Json.list(manifest.getOrDefault("unchangedSkipped", List.of()))) {
                        String entry = String.valueOf(value);
                        int separator = entry.lastIndexOf(" (");
                        String path = separator > 0 ? entry.substring(0, separator) : entry;
                        excluded.add(new com.prreview.domain.model.PinnedTreeMatches.Exclusion(
                                path, "Omitted from captured unchanged tree"));
                    }
                }
                for (String side : List.of("tree", "head")) {
                    var base = root.resolve(side);
                    if (!Files.isDirectory(base)) continue;
                    try (var walk = Files.walk(base)) {
                        for (var file : walk.filter(Files::isRegularFile).toList()) {
                            String path = base.relativize(file).toString().replace('\\', '/');
                            if (Files.size(file) > 128_000) {
                                excluded.add(new com.prreview.domain.model.PinnedTreeMatches.Exclusion(
                                        path, "Oversized captured file"));
                                continue;
                            }
                            if (!com.prreview.domain.model.PinnedTreeMatches.searchable(path)) {
                                excluded.add(new com.prreview.domain.model.PinnedTreeMatches.Exclusion(
                                        path, "Unsupported binary or generated content"));
                                continue;
                            }
                            String text;
                            try {
                                text = Files.readString(file);
                            } catch (java.nio.charset.MalformedInputException binary) {
                                excluded.add(new com.prreview.domain.model.PinnedTreeMatches.Exclusion(
                                        path, "Undecodable text content"));
                                continue;
                            }
                            if (text.indexOf('\0') >= 0) {
                                excluded.add(new com.prreview.domain.model.PinnedTreeMatches.Exclusion(
                                        path, "Null-byte binary content"));
                                continue;
                            }
                            var lines = new ArrayList<String>();
                            for (String line : text.split("\n", -1))
                                lines.add(line.endsWith("\r") ? line.substring(0, line.length() - 1) : line);
                            index.put(path, List.copyOf(lines));
                        }
                    }
                }
                treeIndex = index;
                var unique = excluded.stream().distinct().limit(100).toList();
                treeScope = new com.prreview.domain.model.PinnedTreeMatches.SearchScope(
                        unique.isEmpty(), unique.size(), unique, excluded.size() > 100);
                return com.prreview.domain.model.PinnedTreeMatches.search(
                        sha, literals, treeIndex, unique.isEmpty(), treeScope);
            }
            if (treeScope == null) treeScope = new com.prreview.domain.model.PinnedTreeMatches.SearchScope(
                    false, 0, List.of(), true);
            return com.prreview.domain.model.PinnedTreeMatches.search(
                    sha, literals, treeIndex, treeScope.indexedScopeComplete(), treeScope);
        }

        @Override
        public boolean isCurrent(ChangeSnapshot pinned) {
            return true;
        }

        @Override
        public void close() {}

        private static int count(String patch, char prefix) {
            return (int) patch.lines().filter(line -> !line.isEmpty() && line.charAt(0) == prefix).count();
        }

        private static String category(String path) {
            return com.prreview.platform.github.client.GitHubChangeSource.category(path);
        }
    }
}
