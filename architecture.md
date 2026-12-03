# Architecture

## Phase 1 source changes

The [Phase 1 remediation report](docs/phase1-remediation.md) describes the December 2 deterministic fixes. The application still controls the same pinned, bounded review sequence. With a 32,768-token runtime, 8,192 normal or 12,288 recovery output tokens and a 1,024-token margin, the theoretical input allowances are 23,552 and 19,456 tokens respectively. UTF-8 transport bytes are counted separately. The identified GPT-OSS profile uses O200K with fixed overhead; other models use a byte-based fallback. Safe admission for arbitrary inputs and templates remains unproven. Preflight refusals trigger bounded resegmentation. HTTP deadlines include complete bounded response bodies and cancellation. Candidate lifecycle reporting includes unmatched frozen candidates and explicitly incomplete historical input. Pinned tree search adds scope/exclusion diagnostics and uses the existing `complete` field conservatively for repository-wide coverage. Tool names, inputs, pinning checks, webhook admission, queue persistence and publication fencing are preserved.

The Phase 2 source adds bounded context preparation before primary discovery, deterministic inventory of related changed files, heuristic semantic batching, phase-separated verified-mode scheduling, provenance/coverage outcomes, and explicit base-side evidence anchors for deletion findings. Relationship detection currently covers changed Java imports/package/test-name patterns and TypeScript/JavaScript relative imports/test-name patterns; these are hints, not confirmed dependency edges. GitHub can publish validated deleted-line comments on the base side; other current platform publishers retain the finding and anchor in the report/summary. The current local image includes these changes, but their deployment does not establish improved semantic precision or recall. Phase 3 adds `REVIEW_EXECUTION_MODE` forwarding in Compose and evidence matching that tolerates line-number labels naming the cited pinned line (`ReviewEngine.evidenceMatches`); its partial real-PR evaluation is in the [Phase 3 report](docs/phase3-remediation.md). The [Phase 2 implementation report](docs/phase2-remediation.md) and [offline benchmark guide](docs/evaluation/phase2-benchmark.md) document the implementation, tests, limits and local-only evaluation procedure.

### Context preparation and semantic batching

The source first inventories eligible changed files and patch segments at the immutable base/head snapshot, then prepares bounded pinned context before primary discovery. Complete changed Java, TypeScript/TSX, JavaScript/JSX, HTML, JSON and YAML source/configuration units are eligible for pinned preloading. `CandidateContext` also provides bounded excerpts, imports, declarations, contracts and pinned-tree search with explicit exclusion/provenance. Changed Java files can be related by imports, package and test-name patterns; changed TypeScript/JavaScript files can be related by relative imports and test-name patterns. These relationships are recorded as heuristics, not treated as verified call graphs. Grouping remains bounded by the configured files-per-batch and composed model request budget. Existing adaptive patch segmentation remains responsible for oversized units; it preserves changed lines and original coordinates, and each eligible segment retains its own coverage outcome.

Preparation starts with the changed-file inventory and pinned base/head reads, and can add bounded relative imports and Angular templates from the pinned head; it does not crawl or index the whole repository. Existing bounded tree-search behavior remains separate from this pre-discovery step. General YAML/JSON configuration dependencies, SQL/entity relations, Angular injection, and caller/callee graphs are not resolved. Framework-specific parse trees are not introduced. The report distinguishes available context and relationship hints from uncollected or unsupported relationships so heuristic associations cannot be presented as confirmed dependencies.

### Deleted-line evidence

A finding about a removed line uses an explicit base-side anchor: validated base SHA, original base line and exact removed text, plus `evidenceSide=base`. It is not rewritten into a fabricated head line. GitHub publication can address deleted diff lines on the LEFT side ([GitHub review-comment API](https://docs.github.com/en/rest/pulls/comments?apiVersion=2026-03-10)). The current GitLab and Bitbucket publication paths do not provide deletion-side inline comments, so validated findings remain available in the saved report and summary instead of being dropped. Existing candidate identities and lifecycle accounting apply to these findings too.

A component-oriented, layered Java backend. Controllers translate HTTP to DTOs, services run workflows, repositories own SQL, and platform clients own external API calls. There is no view layer. The neutral `com.prreview` namespace describes the application rather than an author or implementation milestone. One image runs three separate Java processes.

## Delivered requirements

| Functional requirement | Delivered behavior |
| --- | --- |
| Accept review requests | Authenticated GitHub App/repository, GitLab and Bitbucket Cloud webhooks; authenticated manual/CI requests for configured PRs/MRs |
| Queue work asynchronously | Persist the delivery/job before acknowledging; deduplicate deliveries and base/head snapshots |
| Read the correct change | Retrieve metadata, diffs and bounded file context through MCP, pinned to immutable commit SHAs |
| Review code | Build prompts, call the selected model, audit zero-candidate batches on the same pinned context, validate JSON and exact added-line evidence; optionally verify candidates |
| Publish the result | Create/update a marked summary comment, including zero-findings and partial results; retain uncertain publication state for reconciliation |
| Expose progress | Return job state, attempts, failures, analysis and the published-comment URL through the status API |

| Non-functional requirement for this POC | Delivered mechanism and limit |
| --- | --- |
| Reproducible local operation | One Compose startup with five services; Java 21/Maven build runs in Docker; debugger attach configurations are included |
| Durable processing and recovery | PostgreSQL transactions, unique snapshot key, atomic claims, owner fencing and renewable leases; execution is at least once |
| Bounded resource use | Compose defaults: one active job, one file per batch, primary 16K planning context with a 32K local runtime/4,096 output tokens, local clean audit 32K context/8,192 output tokens, 100 batches, 300 calls, 240-second call timeout and shared 3,600-second review deadline; coverage exposes incomplete work |
| Controlled external usage | External inference is disabled by default; explicit repository allowlist, key file, persistent cost reservations and bounded calls are required |
| Diagnosable results | Correlated job IDs, MCP audit decisions, saved coverage/errors/provider metadata and comment reconciliation |
| Verifiable behavior | Real PostgreSQL integration tests, MCP/HTTP/provider contract tests and opt-in live/public-fixture regression checks |

Each full-suite execution is recorded in its own ignored `reports/tests/<execution-id>/` directory with the Git commit, dirty worktree status, porcelain status entries, tracked diff SHA-256, Java/Maven versions, timestamps, complete Maven output and that run's Surefire XML; test totals are computed only from those XML files. The explicit frozen-response replay runner stores raw requests/responses, hashes, source and executable fingerprints, configurations, metrics, reports and adjudications in a separate access-restricted ignored directory. The replay is not part of normal test discovery and does not call an inference model. Its manifest also records any difference between the client request identity/options and the saved generation metadata; such a response replay is not a request-level inference comparison.

These are POC capabilities. The repository includes a temporary OCI deployment recipe for one VPS with GPT inference and Caddy HTTPS; see [deployment](deploy/oci/README.md) and historical [real webhook evidence](docs/evaluation/oci/README.md). Those artifacts do not establish that a VPS is currently deployed. Availability targets, multi-tenant isolation, Kubernetes deployment, distributed inference admission and production capacity guarantees are not delivered. Model evidence validation checks location and format; human review still assesses whether a finding is correct. Production has no configured independent factual-counterevidence adjudicator, so model-disputed claims remain unresolved rather than being suppressed.

## Components and boundaries

```mermaid
flowchart LR
    GH[GitHub, GitLab, Bitbucket webhooks] --> API[API gateway]
    User[Manual HTTP client] --> API
    API --> DB[(PostgreSQL job queue)]
    API --> MCP[MCP gateway]
    DB --> Worker[Agent worker]
    Worker --> MCP
    MCP --> Servers[GitHub, GitLab and Bitbucket MCP servers]
    Servers --> Platforms[Repository APIs]
    Worker --> Model[Ollama or enabled model provider]
    Worker --> Publisher[Platform review publisher]
    Publisher --> Platforms
```

Locally, only the API gateway accepts normal review traffic (`localhost:18081`). On OCI, Caddy publishes 80/443 and proxies to the private API service. GitHub/Bitbucket webhooks use raw-body HMAC; GitLab uses a dedicated secret token over TLS. Repository and fork checks apply before admission; branch names do not filter reviews. GitHub additionally checks contributor association and any supplied installation identity. Manual requests use a separate bearer token. MCP is private and requires its own bearer token plus tool/repository/SHA scope checks. The worker has no HTTP listener. An internal network does not replace these checks.

The MCP gateway routes repository **tools**, not Claude/OpenAI/Ollama inference. It selects a configured MCP server by platform/repository; the server authenticates through a GitHub App installation token, GitLab read token or Bitbucket read token. GitHub credentials are minted by `GitHubApiClient.AppCredential`; there is no standalone broker service. Model selection belongs to `ReviewService`, based on explicit provider/model settings. Publication is a direct platform write with a separate permission path, outside read-only MCP tools.

| Package under `src/main/java/com/prreview` | Responsibility |
| --- | --- |
| `apigateway` | `ApiGatewayApplication`, controllers, request/response DTOs, admission service, webhook policy |
| `agent` | `AgentWorkerApplication`, worker orchestration, prompt batching, finding validation, model clients and optional verifier |
| `mcpgateway` | `McpGatewayApplication`, routing configuration, tool catalog, scope validation and audit |
| `mcp.client` / `mcp.server` | HTTP MCP client; downstream stdio clients and GitHub/GitLab/Bitbucket read-only MCP servers |
| `domain.model` / `domain.port` | Snapshot, finding, job and event models; `ChangeSource` and `ReviewModel` interfaces |
| `persistence.repository` | `PostgresJobRepository`: schema setup, queue, leases, report and publication state |
| `platform.github` / `platform.gitlab` / `platform.bitbucket` | Platform REST clients and comment reconciliation/publishers |
| `common` / `tools` | JSON, secret-file loading, concurrency control; local queue administration |

## Request-to-comment sequence

Branch names never determine eligibility. Every open non-draft PR/MR in an
allowed repository can be reviewed, including feature-to-feature merges.
`base_branch` records the actual destination for snapshot consistency rather
than an allowlist rule. Retargeting is handled by GitHub `edited`, GitLab
`update`, and Bitbucket `pullrequest:updated`. Snapshot uniqueness includes the
destination name so branches sharing a base SHA still receive distinct jobs.

1. `ApiGatewayApplication` registers routes. `ReviewController.handle` authenticates and validates `CreateReviewRequest`; `ReviewRequestService.create` checks configuration, requests a pinned snapshot through `GatewayMcpClient`, and calls `PostgresJobRepository.enqueue`. For webhooks, `GitHubWebhookController.handle` calls `GitHubWebhookPolicy.validate` then the same repository. The HTTP acknowledgement happens **after the enqueue transaction commits**.
   `PlatformWebhookController` handles GitLab/Bitbucket callbacks: authenticate, validate routing metadata and persist `webhook_requests`, then acknowledge. `WebhookAdmissionService` claims these durable receipts, resolves the current snapshot through MCP and admits a normal job. A Bitbucket push resolves only the changed branch's open PRs after receiving that event; there is no periodic remote repository scan. Admission retries at 20-second intervals, up to 12 attempts, with a five-minute recovery lease. Receipt persistence and review-job creation are separate stages; receipt UUIDs are not job UUIDs.
2. `ReviewWorker.once` recovers expired leases and calls `PostgresJobRepository.claim`. It starts a heartbeat and rechecks the pinned base/head and target branch through MCP. Repository code is read as data; it is never executed.
3. `McpGatewayService.invoke` checks authentication, catalog, repository, job context and commit scope. `StdioMcpClient` calls the platform MCP server, which uses `GitHubChangeSource`, `GitLabChangeSource` or `BitbucketChangeSource` to fetch metadata, diffs and file contents.
4. `ReviewService.review` selects the configured model(s). `ReviewEngine.review` builds bounded batches from patches and supplemental context, treats repository instructions as untrusted data, requests schema-constrained JSON, and checks finding paths, added lines and exact evidence. `OllamaModelClient.generate` includes the response schema in the system prompt and calls Ollama `/api/chat`. Optional `CandidateVerifier` evaluates proposed findings. Reports include coverage and failures rather than treating incomplete analysis as clean.
   `review-engine-v3` prioritizes code before configuration/tests/documentation and defaults to one file per call. Oversized patches are split into overlapping diff-line segments with pinned line coordinates. File coverage remains incomplete if any segment fails or is not processed. Segment warnings explicitly disclose the limitations of analyzing interactions across segments. A local audit that reaches its output limit gets one lower-thinking retry under the same shared budgets, then uses the lower-thinking audit for subsequent clean batches in the same review. Adaptation is recorded in the report.
   Zero-candidate executable changes receive a second pass. `clean-review-audit-v4` requires expected behavior to be grounded in supplied code/callers/contracts; language-defined arithmetic alone does not establish a bug. Explicit documentation, test, and lockfile-only batches may skip this redundant pass; malformed or unknown context keeps the audit enabled. This is a cost policy, not a guarantee against false positives or missed defects.
5. With GitHub Checks enabled, the worker starts or reuses the job's check before analysis. It persists the completed report before writing review comments. Under `publicationLock`, the platform publisher revalidates the snapshot, finds its own marked summary, records write uncertainty, then creates or updates that comment. GitHub then reconciles inline comments and completes the check before the database records the terminal state and comment identity. Status derives the comment URL from that identity. Check publication, comments and the database are separate operations; they are not an atomic remote transaction.

## Detailed review orchestrator

This section describes the source rather than the running image. See [current validation and rollout](README.md#current-validation-and-rollout) for the deployed version, offline results and live validation status.

`ReviewService` owns one review session, its model roles, shared call limit, deadline, inference admission and progress sink. `ReviewEngine` owns deterministic file ordering, input construction, segmentation, evidence validation and the final file map. The model returns proposals or scoped investigation requests; the application runs lookups and decides publication and check outcomes. The model cannot invoke tools directly or execute repository code.

| Component | Responsibility in the loop |
| --- | --- |
| `ReviewWorker.once` | Claim, heartbeat, pinned revalidation, session lifecycle and publication |
| `ReviewService.limited` | Shared call/deadline enforcement, provider attempts, usage and progress |
| `ReviewEngine.review`, `PatchSegments.split` | File ordering, bounded diff inputs, exact line maps and result aggregation |
| `SemanticBatchPlanner` | Bounded heuristic relationships among changed Java/TypeScript/JavaScript files; not a whole-repository dependency index |
| `CleanReviewAuditor.generate` | Second pass for zero-candidate batches and bounded output-limit adaptation |
| `DiscoveryReviewer.generate` | Opt-in pinned-context discovery, even with existing candidates, before candidate validation/verification |
| `CandidateVerifier.generate/annotate` | Check candidates, record terminal outcomes separately from technical failures, and mark affected coverage partial on failure |
| `CandidateContext.input` | Immutable head context, declaration excerpts and matching pinned OpenAPI operations |
| `JsonRetryModel.generate` | One same-role retry for malformed JSON through the shared budget wrapper |
| `ReviewService.summarize` | Overview synthesis after coverage/verification aggregation, with one bounded retry |
| `GitHubReviewPublisher`, `GitHubInlinePublisher`, `GitHubCheckPublisher` | Owned summary, inline reconciliation and deterministic merge-check outcome |
| `PostgresJobRepository` | Durable job/report/progress state, leases, owner fencing and publication lock |

```mermaid
sequenceDiagram
    participant Client
    participant API
    participant DB as PostgreSQL
    participant Worker
    participant MCP
    participant Model
    participant GitHub
    Client->>API: POST /api/reviews
    API->>MCP: Resolve eligible immutable snapshot
    API->>DB: Commit deduplicated job
    API-->>Client: jobId and statusUrl
    Worker->>DB: Claim and start renewable lease
    opt GitHub Checks enabled
        Worker->>GitHub: Start or reuse MCP PR review
    end
    Worker->>MCP: Revalidate base, head and destination
    Worker->>MCP: Prepare bounded related-file context from pinned changes
    loop Every bounded primary review unit or patch segment
        Worker->>MCP: Optional pinned file context
        Worker->>Model: Primary review with exact addedLines
        opt Primary returns zero candidates
            Worker->>Model: Clean-audit second pass
        end
        opt Contextual discovery enabled
            Worker->>Model: Plan questions about the changed code
            Worker->>MCP: Bounded pinned-tree lookups
            Worker->>Model: Discover additional defects from enriched context
        end
        opt REVIEW_EXECUTION_MODE=per-batch and verified
            Worker->>MCP: Pinned head and matching contract operation context
            opt GitHub investigation enabled
                Worker->>Model: Request focused lookups for the existing candidates
                Worker->>MCP: Run bounded lookups against pinned head
            end
            Worker->>Model: Verify existing candidates
        end
        Worker->>DB: Save role, files and call counters
        Note over Worker: Validate output and merge file results
    end
    opt REVIEW_EXECUTION_MODE=phase-separated and verified (default)
        loop Candidates collected across completed primary units
            Worker->>MCP: Pinned head and matching contract operation context
            opt GitHub investigation enabled
                Worker->>Model: Request focused lookups for the existing candidates
                Worker->>MCP: Run bounded lookups against pinned head
            end
            Worker->>Model: Verify existing candidates
        end
    end
    Worker->>Model: Bounded overview synthesis
    Worker->>DB: Save final report
    Worker->>GitHub: Reconcile summary and inline comments
    Worker->>GitHub: Complete optional advisory check
    Worker->>DB: Save terminal state and comment ID
    Client->>API: GET /api/reviews/{jobId}
    API-->>Client: progress, report and commentUrl
```

### File and segment loop

The engine enumerates the snapshot once, then orders executable code before configuration, tests and documentation. The default batch contains one file, or one segment of that file. A new file's complete added patch is reviewed when it fits. A modified file carries its before/after diff; immutable head and base contents supplement it only when the serialized context fits. The file-read tool accepts only the job's pinned base or head SHA; for forks, head reads use the source repository and base reads use the target repository. State and close operations remain head-scoped. Legacy head-only backends may leave base context unavailable, which is reported. Reads are cached by commit and path within the engine session.

`PatchSegments` splits oversized unified diffs at source lines while preserving original old/new coordinates. It overlaps up to three nearby lines and packs adjacent hunks back into bounded contexts. Twenty-six small hunks can therefore occupy two calls instead of twenty-six. No changed line is intentionally dropped to make a prompt fit. Unsupported patches and oversized individual lines remain pending. Policy-excluded generated files and missing-patch image assets are explicitly reported as excluded; a missing source patch is not treated as reviewed.

```mermaid
flowchart TD
    Snapshot[Pin and enumerate the snapshot] --> ContextPrep[Prepare bounded pinned changed-file context]
    ContextPrep --> Plan[Group related changes and plan bounded segments]
    Plan --> Next{Next primary unit within budgets?}
    Next -->|Yes| Context[Build bounded semantic-unit patch and exact addedLines map]
    Context --> Primary[Primary model call]
    Primary --> Valid{Valid response after bounded JSON retry?}
    Valid -->|No| Partial[Record error and incomplete coverage]
    Valid -->|Yes| Empty{Zero candidates?}
    Empty -->|Yes| Audit[Clean-audit second pass]
    Empty -->|No| Discovery[Optional contextual discovery]
    Audit --> Discovery
    Discovery --> Evidence[Check path, added line and exact evidence]
    Evidence --> Stage[Save candidates and primary coverage]
    Stage --> Next
    Next -->|No| Pending[Mark unprocessed work pending]
    Pending --> Verify{Verified mode and candidates to verify?}
    Verify -->|Yes| Head[Read pinned head and matching contract operations]
    Head --> Investigate[Optional bounded GitHub investigation]
    Investigate --> Judge[Verify candidates without adding findings]
    Judge --> Merge[Merge findings, descriptions and coverage by path]
    Verify -->|No| Merge
    Partial --> Next
    Merge --> Overview[Synthesize PR overview with one bounded retry]
    Overview --> Aggregate[Compute file and PR maximum severity]
    Aggregate --> Persist[Persist report and publish actual result]
```

Before inference, the worker prepares a bounded context from the pinned changed-file inventory and plans semantic review units. The current relationship hints use Java package/import and test-name patterns plus TypeScript/JavaScript relative imports and test-name patterns; they are heuristic grouping signals, not a confirmed dependency graph. Each unit and any split segments remain subject to the existing request, file-count and review budgets. In verified mode, `REVIEW_EXECUTION_MODE=phase-separated` (the default) finishes primary discovery, audits and candidate repairs across planned units before verifying collected candidates; `per-batch` retains legacy ordering and verifies candidates immediately after each unit.

After changed patches and optional full changed files are admitted, the primary may include pinned-head relative imports and Angular templates, following at most two dependency edges. It admits at most 12 files and 256 KiB with at most 40 read attempts per batch; unavailable, oversized and budget-omitted dependencies are recorded in `contextUse`. These heuristics do not discover arbitrary callers, Java dependencies or external contracts. If a later provider or recovery budget rejects the request, optional context is removed before the changed patch is split.

The planner and provider independently enforce the input allowance and keep transport bytes separate. For the identified GPT-OSS digest and Ollama version, the provider estimates O200K tokens for the prompt and schema plus fixed template overhead; unsupported models use a byte-based fallback. Observed samples are not a universal proof that every model template or input is bounded. Initial and recovery output reservations are checked separately; an oversized recovery is replanned instead of truncating evidence.

Every segment has to complete successfully for its file to be analyzed. A successful later segment cannot overwrite an earlier partial result. The saved report contains:

| Field | Meaning |
| --- | --- |
| `coverage` | One status and reason per enumerated path: analyzed, excluded, pending or partial |
| `patchSegments` | Segment count for split files; warnings explain the cross-segment limitation |
| `fileSummaries` | Behavioral change descriptions collected per file/segment |
| `fileReviews` | Path-keyed coverage, descriptions, accepted findings and maximum severity |
| `overallSeverity` | Deterministic maximum of accepted findings: NONE, LOW, MEDIUM, HIGH, CRITICAL |
| `rejectedFindings` | Original proposals that failed schema/location/evidence validation |
| `verification` | Preserved primary candidates, verifier decisions, per-candidate outcomes and failures |
| `discoveryPass` | When enabled: pre-discovery candidates, additional proposals, lookup diagnostics and completion/failure per batch |
| `candidateOutcomes` | `published`, `refuted`, `withheldUnproven` and `notVerified` counts; `notVerified` counts primary proposals in batches without per-candidate evidence checks |
| `refutedCandidates`, `withheldCandidates` | Disputed candidates with validated counter-evidence, and candidates withheld as unproven, respectively |
| `changeOverview`, `detailStatus` | Synthesized behavioral overview/change bullets and synthesis completeness |
| `jsonRetries` | Malformed-JSON retries by role, with recovered, failed or incomplete status |
| `inference`, `usage` | Configured roles, actual attempts, observed tokens, durations and budget limits |

Coverage and severity are independent: NONE with partial coverage is not a clean review. A verified report can remain partial even when every diff was supplied, for example if required pinned context was unavailable or a verifier response failed validation. A valid citation proves the text is present, not that the model's interpretation is correct.

Decision policy (`hosted-reviewer-v1`): **Published** means the verifier supports the candidate and the publication gate retains it as a finding; it does not confirm the remote write. **Refuted** means the verifier disputes the candidate and every counter-evidence citation was visible to the verifier and matches the pinned text, with at least one citation outside the candidate line. **Withheld as unproven** covers uncertain judgments and support or disputes without validated evidence. **Technical failure** (such as a model error, timeout, invalid verifier response or unavailable required pinned context) leaves coverage partial. Separately, primary candidates are validated one by one (evidence, coordinate repair, classification, claim). Only rejected candidates get one structured retry, subject to the shared budget; the retry goes to the first-pass model, not to discovery. Valid candidates proceed to verification. Candidates still invalid are recorded in `unrecoveredCandidates` and leave their files partial; `invalid-primary-withheld` applies only when no candidate remains. Verifier decisions are parsed per index: missing, duplicate or invalid decisions, and supported verdicts whose citations fail validation, get one retry limited to those indexes. Only those indexes are accepted from the retry. Candidates still undecided are recorded in `incompleteCandidates` (`partially-verified`) and leave their files partial. Textual uniqueness does not refute claims of duplicate entities or behavior. Withholding is not a guarantee of higher detection or precision.

Investigation (`REVIEW_INVESTIGATION`, default on, GitHub): after discovery and before judging a batch, a non-reasoning call of the verifier model requests lookups about existing candidates (who calls the changed code, where a symbol is defined, what a contract or test requires). The application runs up to six lookups against the pinned head: `search_tree` returns bounded snippets from an index of text blobs (each size and SHA-1 verified, at most 600 files and 16 MB, binaries and files above the read limit excluded, incompleteness flagged), and reads return up to 41 numbered lines. Application-derived symbol and route lookups fill unused slots. The application tries to reserve 8,000 input bytes for `pinnedInvestigation` without dropping required candidate locations. Only lines shown to the verifier can be cited. An optional lookup failure does not itself fail verification; the verifier cannot add findings the primary did not propose.

Publication gate (`REVIEW_PUBLICATION_GATE`): `agreement` (default) requires both models to assign the same claim classification plus the structured evidence for that class. `evidence` requires a supported verdict with a concrete trigger, execution path and effect, and one or two verified pinned evidence lines of which at least one is not the candidate line; classification labels are not compared. `recall`, used by the local deployment, favors not missing defects: every validated primary candidate is published unless the verifier refutes it with validated pinned counter-evidence. Uncertain verdicts, missing decisions and verifier failures publish the candidate as `published-unverified` instead of withholding it or marking the file partial; the PR summary counts them separately. A primary candidate whose quotation still fails validation after the structured retry cannot anchor an inline comment; under `recall` it is kept as an `unanchoredCandidates` entry (file, line, severity, claim), listed in a visible summary section, and counted by the check like a finding (HIGH/CRITICAL fails it). Every decision records what the evidence gate would have concluded (`evidenceGate`), so both gates can be evaluated on the same run.

`ReviewReplay` (`com.prreview.tools`) replays this pipeline offline from a captured fixture (`pr.json`, `files.json`, `head/` and `base/` contents, optional `tree/` with the unchanged files of the pinned head). With `REPLAY_FROZEN_REPORT` it replays the primary proposals recorded in an earlier report, so verification changes are compared on identical candidates. Only these explicitly trusted frozen adapters may preserve candidate IDs; ordinary model responses receive generated lifecycle IDs, and duplicate supplied IDs cannot collapse distinct candidates. The corpus replay aligns model role settings with the reviewed production profile, while recording its fake-provider/no-inference and discovery-disabled differences (saved verifier responses do not include discovery responses). It runs with the same 128,000-byte read limit, excerpt, uniqueness and line-search semantics. It never contacts the repository host or publishes, and refuses external inference.

Contextual discovery (`REVIEW_DISCOVERY_PASS`, default `false`, `contextual-discovery-v2`) is a separate experiment. In `context` mode it stops after the lookups (`context-only`): no second call and no new candidates, only the handoff below. A failed or oversized lookup step in this mode records `context-unavailable` and a warning; the batch is verified with the standard context and its coverage is unchanged. `true` runs the full pass. The plan is recorded as `plannedRequests`; offline replays can reuse it (`REPLAY_FROZEN_LOOKUPS`) so compared arms receive identical lookups. It is not an extension of candidate verification. The wrapper runs after the primary/clean audit and before `CandidateVerifier`, in both single and verified modes. Up to three added-line anchors per file (20 total) guide pinned-head context selection without asserting a defect. Existing findings are supplied as `change.existingFindings` with instructions to seek different root causes rather than repeat them. One call of the primary model plans lookups; application-controlled retrieval reuses `CandidateContext` against the pinned tree; a second call searches for additional introduced defects. The original findings are preserved in a successful merged result; only exact duplicate proposals are removed, not all claims on the same line. A merged output above the normal 20-finding limit fails explicitly rather than truncating findings. The pass shares the model-call/deadline budget and records the `discovery` role. Its input limit is 28,000 UTF-8 bytes with 8,000 reserved for lookups, further constrained by provider request budgets. Missing required context still fails the batch before any call. Invalid plans, failed calls or invalid output after the first pass record `failed-initial-findings-preserved`: the first-pass findings are returned and verified, and the batch's files become partial with the failure reason. It requires a GitHub source. With a frozen primary, the recorded first pass is replayed and only discovery is live, isolating its effect.

Lookups included during discovery are handed to the verifier: they are re-executed against the pinned head (not copied as text), placed first in `pinnedInvestigation` (origin `discovery`, within the six-lookup and reserved-byte limits) and counted in `discoveryHandoff`, even with `REVIEW_INVESTIGATION=false`. In the A/B/C replay (same candidates and recorded lookups, two rounds), context only retained 4/4 and 3/4 planted defects versus 3/4 and 2/4 without it, with no control findings. Adding new proposals retained 4/4 twice but published a false control finding in one round, and an earlier run published two. Repeated allegations and invalid structured responses must be measured separately from missed discovery. The experiment is not enabled by default on the strength of passing unit tests; the local deployment opts into `context` mode only (see the README rollout status).

### Audit, verification and summary

`CleanReviewAuditor` runs a second correctness pass when the primary returns no candidates on executable changes. Documentation-only, test-only and lockfile-only batches are recorded as skipped; mixed/unknown batches remain audited. With the default medium-thinking Ollama audit, reaching the output limit triggers one low-thinking retry. After that event, subsequent clean audits in the same review use low thinking directly. The report records `clean-review-audit-v4`, each audit status, skip reason and adaptation. The retry and all other model calls consume the same budget. An incomplete audit cannot produce a clean result.

In `REVIEW_MODE=verified`, `CandidateVerifier` first validates primary evidence, then checks only those candidates. Each finding must separate a concise, falsifiable defect claim from its supporting explanation. The verifier receives file, line, exact evidence and that claim, but not the primary explanation or proposed severity. `CandidateContext` retrieves the same file at the pinned head and checks candidate coordinates and evidence. It supplies the complete file when it fits. Otherwise, numbered neighborhoods around candidate locations are mandatory before optional symbol excerpts, with declaration-first selection and whole-file occurrence counts when the blob is available. Overlapping neighborhoods are merged; their radius shrinks from 24 to 12, 6 or 2 lines to fit the byte budget. When a relevant relative import points to another changed file, bounded declaration excerpts are added. If required context cannot fit, that is a technical failure. Before optional head excerpts, the application can include up to three operations matched by `operationId` from up to three changed `openapi.json` contracts, with bounded local component references. Partial excerpts cannot prove absence and unavailable related context is flagged. Original proposals, verifier decisions and per-candidate evidence-check results remain available in the report.

The verifier budget reserves space for both incomplete-context indicators before selecting optional content. False indicators are removed from the final payload; true indicators remain visible. If the assembled verifier request exceeds its budget, optional primary base content, head content and dependencies are removed in stages; `primaryContextOmissions` records each affected file and field. The pinned candidate context is then selected again. The original patch and candidate evidence are never shortened to fit, and a context that still exceeds the limit remains partial.

For GitHub changed files above the 128,000-byte file-read limit, a separate opt-in excerpt operation scans the bounded GitHub response, strictly decodes UTF-8/Base64, and verifies the complete blob size and Git SHA-1 before returning numbered lines. GitHub's 2,000,000-byte HTTP response limit and the existing file-read limit are unchanged; the duplicated MCP response is bounded below 128,000 bytes. Only the pinned head and changed path are allowed. In `candidate-verification-v2`, up to 20 candidates per batch are retrieved individually, with at most two attempts per location (radius two, then zero); candidate context failures are recorded by index and do not authorize those candidates. A failure during a decision's line recheck likewise retains that candidate without discarding independently verified candidates. A verified scan does not make its returned excerpt a complete file: it supplies no absence or occurrence counts, and missing contract/import context remains flagged. Decisions re-read each cited line and require it to have been visible in the verifier input. With excerpt-only evidence, claims classified as `other` are conservatively withheld because they may depend on absence; supported multiple-occurrence claims still require two distinct matching full lines and semantic verification.

Primary coordinate repair selects exactly one added line from the original segment. GitHub compares the unchanged evidence as a whole line after stripping only outer whitespace, then requires the exact selected line at the corrected head coordinate and a unique whitespace-normalized match across the complete pinned head. Other platforms retain literal matching. A partial quotation of the originally cited line is not repaired. For GitHub, if the full-file read is unavailable, `check_unique_line` scans the complete bounded blob, checks UTF-8, size and Git SHA-1, and returns only a scoped identity and boolean proof. Both input strings are bounded to 16,000 UTF-8 bytes and the serialized request to 120,000 bytes. This check is stricter than literal uniqueness when different indentation yields duplicate matches, and it does not alter the evidence or establish duplicate defects. The report audits the original coordinate and repair attempt. An ambiguous or mismatching quote follows the primary retry policy; a failure to fetch the required pinned head is a technical failure.

Runtime evidence from the verifier is distinct from the primary added-line anchor. The default `agreement` gate requires one or two pinned citations and a concrete trigger, execution path and effect for runtime claims. The local deployment instead uses the `recall` gate. The validator accepts a trimmed exact substring on the cited visible line. If the coordinate is wrong, a quotation of at least eight characters may be relocated only if it matches one line in the full pinned file when available, or one line in the known investigation or contract context otherwise. The repaired line must still have been visible to the verifier. For claims other than `multiple_occurrences`, citations in `occurrences` can supply runtime evidence when `runtimeEvidence` is empty. These checks do not prove causality or natural-language entailment. Lexical overlap and a model's disputed verdict are not causal refutation. A finding is `supported` only when pinned evidence checks pass; it is `refuted` only when valid counter-citations, a concrete counterargument and independently established counterevidence all pass. No independent factual-counterevidence adjudicator is configured in production, so disputed model decisions remain `unresolved`. Under the local `recall` gate, unresolved and unavailable candidates are retained as `published-unverified`; only a supported outcome with valid evidence is marked verified. The exact semantic state, evidence state and publication disposition are recorded separately.

The original `/mcp` catalog and two-argument GitHub stdio server retain their legacy tools. Excerpts use authenticated `/mcp-v2` (`0.4.0`), uniqueness proofs use `/mcp-v3` (`0.5.0`), and bounded line search and pinned tree search use `/mcp-v4` (`0.6.0`); earlier catalogs are unchanged. The gateway's GitHub subprocess requests `--line-search-v1`, while `--unique-line-v1` and `--excerpt-v1` remain available to legacy clients. `find_lines` scans the same integrity-checked blob and returns at most 32 lines containing one of up to eight 3–200 character literals, flagging truncation; it never returns the file. Older gateways or unsupported platforms retain full-file-only coordinate checks and otherwise fail closed. These profiles do not expand job, repository, path or SHA scope.

A changed OpenAPI JSON contract above the read limit is never parsed as a complete document. The application locates matching `operationId` lines with `find_lines`, reads the enclosing operation and its `#/components/...` definitions through verified excerpts (cached per review, bounded to 80 retrievals), and accepts a block only when it closes at its own indentation and parses as a JSON object. Each entry is marked `source: verified-excerpt` with its line range, and `contractScope` states that the rest of the contract cannot establish absence. Unresolved operations or references set `contractContextIncomplete`; an incomplete optional context does not itself make coverage partial.

Before local inference, `OllamaModelClient` recursively orders schema object keys and uses that same schema in the prompt and native format constraint; array order is preserved. This removes JVM-dependent map ordering from the model contract. `JsonRetryModel` retries malformed primary/audit/verifier JSON once with the same pinned input and role. Chat requests send `truncate:false` at the request root, not inside `options`; Ollama 0.40.16 rejected a 40,067-token probe against a 32,768-token context with HTTP 400. Implementation admission remains conservative because exact tokenizer equivalence is not assumed. A reasoning-enabled Ollama verifier that exhausts output gets one effective fallback using the GPT-OSS low named level with the larger recovery output allowance (`verifier-gpt-oss-low-larger-output-fallback`). Requested and resolved thinking settings remain separate in provider metadata. Retries use the same call, deadline and external-cost limits and contribute to usage. Exhausted or unsuccessful retries remain explicit.

After candidate/audit results have been aggregated, an independent bounded call synthesizes the PR overview from file descriptions and coverage. It does not receive invented features based on filenames. Internal model control markers are rejected from summary prose, change descriptions, explanations and overview bullets. Invalid overview JSON or content receives one retry; a second failure leaves `detailStatus=partial` and an explicit error. The loop does not retry indefinitely or switch providers automatically.

### Budgets and runtime context

| Control | Compose default | Effect |
| --- | --- | --- |
| `OLLAMA_CONTEXT_LENGTH` | 16,384 | Planner context; reserves output/instructions and bounds serialized input to 11,288 UTF-8 bytes with the default output |
| Local Ollama runtime `num_ctx` | 32,768 | Common context size across local roles; avoids context-only reloads when roles share a model. Different models can still reload weights |
| `REVIEW_FILES_PER_BATCH` | 1 | Default isolation by file/segment |
| `REVIEW_MAX_BATCHES` | 100 | Maximum planned batch iterations |
| `REVIEW_MAX_MODEL_CALLS` | 300 | Shared primary, audit, retry, verifier and overview calls |
| `REVIEW_OUTPUT_TOKENS` | 4,096 | Primary output cap |
| `CLEAN_AUDIT_OUTPUT_TOKENS` | 8,192 | Audit output cap; separately configurable |
| `REVIEW_TIMEOUT_SECONDS` | 240 | Per-call timeout from Compose |
| `REVIEW_TOTAL_SECONDS` | 3,600 | Shared review-session deadline |

The byte-based token estimator is not an exact tokenizer or a validated upper bound. The larger runtime context does not authorize unbounded input: verifier and overview inputs have separate explicit byte limits. Exhausting any limit yields partial coverage rather than silently skipping files. More files, large patches, audits and candidate verification increase latency; no two-to-five-minute completion guarantee is made. External inference remains explicitly opt-in and repository-scoped.

An Ollama HTTP 400 is converted to `RequestTooLarge` only for a recognized context-overflow message. Ollama 0.40.16 reports `request (<requested> tokens) exceeds the available context size (<available> tokens), try increasing it`; the adapter preserves that provider message and extracts both counts. It also retains support for the two previously recognized context-length phrases. Other HTTP errors, including unrelated 400 responses or malformed provider JSON, remain explicit provider failures. The typed signal activates the existing bounded adaptive resegmentation path; failed recovery leaves coverage partial.

### Publication and merge checks

The summary shows the pinned commit, assessment, overview, severity counts, finding locations, per-file changes and coverage limitations. Its table is bounded by comment length rather than an arbitrary 50-file cutoff; the API report retains the complete file map if the published body must be shortened. GitHub inline COMMENT reviews use validated added lines. Their identity includes repository, PR, head SHA and a digest of path/line/evidence. Retrying reuses owned comments instead of blindly adding them. A previous finding no longer retained on the same revision is labeled accordingly in its existing thread. Automatic resolved/newly-missed classification across different revisions is not implemented.

When `GITHUB_CHECKS_ENABLED=true` (disabled in the local deployment), `MCP PR review` starts in progress and concludes `success` only for a complete/current/enumerated report with all files analyzed or excluded by policy, no errors or rejected findings, completed candidate verification when enabled, and no HIGH/CRITICAL findings. Every other outcome, including unexpected execution/publication failures, concludes `neutral` (advisory; GitHub treats it as passing) unless `REVIEW_CHECK_BLOCKING=true` restores `failure`. Inline reviews always use the `COMMENT` event, so the bot never requests changes. The summary comment and check output show refuted and withheld candidate counts separately from incomplete file coverage.

Checks require the GitHub App and installation to grant Checks write. Merge enforcement additionally requires the destination branch rule to require this check from the App, preserving existing checks such as `security`. Creating a check alone does not configure branch protection. A configuration-only neutral registration check on a destination commit is distinct from the real review check on a PR head. No component merges a PR.

### Progress and recovery loop

The worker persists `jobs.progress` before/after model attempts: `role`, `files`, `callState`, `expectedFiles`, `attemptedModelCalls`, `completedModelCalls`, `maxModelCalls`, `lastActivityAt`. `GET /api/reviews/{jobId}` returns this nullable object independently from `report`. It contains no prompts or source code. Counters measure provider requests, not reviewed files; a returned response can still fail JSON or evidence validation. Terminal jobs can retain their last progress sample; the job state determines whether work is still active. Progress timestamps describe model activity, while a separate heartbeat renews the lease during long calls.

```mermaid
stateDiagram-v2
    [*] --> queued
    queued --> running: Atomic claim and new owner
    running --> publishing: Report saved and comment write started
    publishing --> succeeded: Complete report published
    publishing --> partial: Incomplete report published
    running --> failed: Execution failure
    publishing --> failed: Definite publication failure
    running --> superseded: Snapshot changed
    publishing --> superseded: Snapshot changed
    publishing --> publication_uncertain: Ambiguous remote write
    running --> queued: Lease expired
    publishing --> queued: Lease expired
    failed --> queued: Administrative retry
    publication_uncertain --> queued: Reconcile and retry
    partial --> queued: Explicit reanalyze
    succeeded --> queued: Explicit reanalyze
```

Progress is visibility, not a durable per-file resume checkpoint. Interrupted analysis starts again from the pinned snapshot after lease recovery. A saved final report can be reused during publication retry after snapshot revalidation. `reanalyze` clears the saved analysis/progress for a terminal job while retaining comment identity; duplicate POST requests alone do not recompute a terminal result. Save the previous result before reanalysis when comparing versions.

## Authentication and security

The source repository is a resource identifier, not an authenticated caller. The caller is a provider delivering an authenticated webhook, or a CI job/user sending an HTTP request. Repository-read credentials are a separate outbound concern.

| Connection | Authentication and checks |
| --- | --- |
| GitHub -> `POST /webhooks/github` | `GitHubWebhookPolicy.validate` verifies raw-body `X-Hub-Signature-256`, repository ID/name, contributor association and fork policy. An App payload's installation must match configuration. Repository hooks omit installation; the worker still uses only the configured installation. Delivery UUID/body hash suppress duplicate jobs. |
| GitLab -> `POST /webhooks/gitlab` | Constant-time `X-Gitlab-Token` comparison over TLS; configured project ID/path, MR action/state/draft, same-project source/target; any destination branch is accepted. Dedicated webhook secret, distinct from read/publish API tokens. Signing-token authentication is not implemented. |
| Bitbucket -> `POST /webhooks/bitbucket` | Raw-body HMAC-SHA256 in `X-Hub-Signature`; configured repository, open non-draft same-repo PR; any destination branch is accepted. Push admissions pin the pushed commit instead of trusting a temporarily stale PR-list hash. Separate push and PR-update deliveries share one snapshot job. |
| CI/user -> `POST /api/reviews` and `GET /api/reviews/{id}` | `Authorization: Bearer <api-token>`, checked by `ReviewController.handle`. The token comes from `API_TOKEN_FILE`; requests are restricted to configured repository targets. This POC has one shared API token, not per-user or per-repository identities. |
| API/worker -> MCP gateway | Separate internal bearer token, approved tool catalog, configured repository routing and pinned job/commit/path scope |
| Services -> GitHub/GitLab/Bitbucket | GitHub App private key signs a JWT used to obtain a repository-scoped installation token. Reads request read permissions; publication requests Pull requests write and additionally Checks write when native checks are enabled. GitLab and Bitbucket use separate read and publish token files. Bitbucket API tokens use the configured Atlassian email for Basic authentication. These credentials are never supplied in the review request. |
| Worker -> inference | Ollama is local to the Compose environment. External requests use the provider key over HTTPS, after the explicit external-data and budget checks. |

**GitHub App webhook setup:** configure the App callback as `https://<reachable-api-host>/webhooks/github`, select JSON, and configure the same secret as `secrets/github-webhook-secret`. Install the App on allowed repositories and subscribe to Pull request events. Opening/updating an eligible PR then triggers the review directly; a GitHub Actions workflow is not required for this path.

Alternatively, configure a JSON repository webhook for Pull requests on each allowed GitHub repository, using the same callback and its configured receiver secret. The OCI acceptance uses repository hooks; the existing App supplies outbound access. GitLab uses `/webhooks/gitlab` with Merge request events and `GITLAB_WEBHOOK_SECRET_FILE`. Bitbucket uses `/webhooks/bitbucket`, PR created/updated and repository push events, with `BITBUCKET_WEBHOOK_SECRET_FILE`. These two routes are registered only when their corresponding secrets are configured. The standalone VPS Compose mounts them; local Compose can opt in with equivalent environment/secret mounts. [Setup instructions](deploy/oci/README.md) include the exact secret-file locations and administration scripts.

**GitHub Actions or GitLab CI setup:** store the value of `secrets/api-token` as a CI secret such as `PR_REVIEW_API_TOKEN`, and the reachable HTTPS base URL as `REVIEW_API_URL`. A hosted CI runner cannot reach the developer computer's `localhost`. Provide the token only to trusted jobs. The request is:

```http
POST /api/reviews
Authorization: Bearer <PR_REVIEW_API_TOKEN>
Content-Type: application/json

{"platform":"github","repository":"owner/repository","number":123}
```

A GitHub Actions job obtains the repository and number from `github.repository` and `github.event.pull_request.number`. A GitLab MR pipeline uses `platform=gitlab`, `CI_PROJECT_PATH` and `CI_MERGE_REQUEST_IID`. A Bitbucket PR pipeline uses `platform=bitbucket`, `BITBUCKET_REPO_FULL_NAME` and `BITBUCKET_PR_ID`. It receives a job/status URL and can poll using the same bearer token. CI is optional; configured provider webhooks trigger reviews directly.

Only the API gateway is exposed for incoming review traffic. Local PostgreSQL/Ollama ports and optional debugger ports bind to loopback; MCP has no default host port. Public HTTPS terminates at the configured tunnel/reverse proxy. The delivered controls use signatures, tokens and allowlists; IP filtering, OIDC, per-caller scopes and internal TLS are not implemented. Repository text is untrusted model input, and repository code is never executed. Credentials live in ignored `secrets/` files with per-service mounts; `.env` contains settings.

## HTTP contracts

Machine-readable contract: [open-api.yaml](open-api.yaml).

| Method/path | Authentication | Contract |
| --- | --- | --- |
| `GET /health` | None | `200 {"status":"UP","component":"api-gateway"}` |
| `POST /api/reviews` | `Authorization: Bearer <api-token>` | Exactly `{"platform":"github","repository":"namespace/repo","number":1}`; platform is `github`, `gitlab` or `bitbucket`; `202` new job, `200` duplicate; `{jobId,state,duplicate,statusUrl}` and `Location` header |
| `GET /api/reviews/{uuid}` | Same API token | `200` with job identity, state, attempts, failureCode, publicationState, commentId, commentUrl, timestamps, nullable progress and nullable report; `404` unknown job |
| `POST /webhooks/github` | GitHub `X-Hub-Signature-256` over raw body, delivery and event headers | GitHub payload; `202` persisted delivery, `200` duplicate; no model work runs in this request |
| `POST /webhooks/gitlab` | `X-Gitlab-Token`, delivery identity and event headers | Native MR payload; `202 {outcome,reviews:[{receiptId,duplicate}]}` after durable receipt; `200` ignored |
| `POST /webhooks/bitbucket` | `X-Hub-Signature` over raw body, `X-Request-UUID`, `X-Event-Key` | Native PR/push payload; same durable-receipt response; `200` ignored |

Manual API errors: `400` invalid input/snapshot, `401` missing or incorrect bearer, `403` disallowed target, `413` oversized body, `503` unavailable dependency. Open, non-draft changes in configured repositories are accepted regardless of source or destination branch name. The internal MCP transport is `POST /mcp` with MCP JSON-RPC and protocol/session headers, not an ordinary REST repository endpoint; use `GatewayMcpClient`.

## Database model

Source of truth: `src/main/resources/db/schema.sql`. Default schema: `review`. Initialization is serialized with a PostgreSQL advisory lock; existing queue data is retained.

```mermaid
erDiagram
    JOBS o|--o{ DELIVERIES : referenced_by
    JOBS {
        uuid id PK
        text platform
        bigint repository_id
        text repository
        int pr_number
        bigint installation_id
        char40 base_sha
        char40 head_sha
        text base_branch
        timestamptz source_updated_at
        text state
        int attempts
        text run_owner
        timestamptz lease_until
        jsonb report
        jsonb progress
        text failure_code
        text publication_state
        bigint publication_id
        timestamptz created_at
        timestamptz updated_at
    }
    DELIVERIES {
        uuid delivery_id PK
        char64 payload_hash
        text event
        text action
        text outcome
        uuid job_id FK
        timestamptz received_at
    }
```

`jobs` has a unique index on `(platform, repository_id, pr_number, base_sha, head_sha, base_branch)` and an index on `(state, created_at)`. A delivery can reference zero or one job; multiple deliveries can reference the same snapshot job. Reusing a delivery UUID with a different payload hash is rejected. No raw webhook body or credential is stored. The `report` JSONB contains findings, coverage, model metadata and retrieval trace. GitLab MRs and Bitbucket PRs use the shared `pr_number` column and zero `installation_id`. Bitbucket's numeric `repository_id` is a configured local queue key, not its remote UUID. [Bitbucket details](docs/bitbucket-platform.md) describe platform-specific retrieval, publication and current validation limits.

`webhook_requests` is the durable pre-admission inbox for GitLab/Bitbucket. Its UUID derives from platform, provider delivery and PR number or changed branch. Columns retain repository/PR/branch/head, event/action, payload hash and provider delivery identity, plus state, attempts, retry time and lease. States are `queued -> processing -> complete`, or `failed` after 12 unsuccessful admissions. Only normalized metadata is stored. A callback commits this receipt before HTTP 202; the admission worker later creates/reuses a normal job and its correlated `deliveries` record. Database consumption is asynchronous; remote reads occur only in response to received callbacks.

### Claims with two worker pods

**Yes: two pods sharing the same PostgreSQL database and schema cannot claim the same queued job.** `claim` takes a short transaction-level admission lock, checks global/per-repository active limits, then uses `FOR UPDATE SKIP LOCKED` and one atomic update to set `running`, increment attempts and assign `run_owner` and `lease_until`. The transaction commits before network or model work. There is no long-lived row lock during inference.

The worker renews its default 90-second lease. Report/publication/finish writes require the current owner and an unexpired lease. `recoverExpired` requeues abandoned running/publishing jobs; a new claim assigns a new owner, so stale-owner writes fail. Configure identical limits in every pod; `WORKER_MAX_JOBS` also controls local worker threads. Inference admission is process-local, not a distributed GPU semaphore. MCP review contexts are also held in gateway memory; scaling the MCP gateway itself requires session affinity or a different context-storage design.

Normal states are `queued -> running -> publishing -> succeeded`. Terminal alternatives are `partial`, `failed`, `superseded`, and `publication_uncertain`. Expired running/publishing jobs return to `queued`. An administrative retry requeues failed/uncertain jobs; it preserves any saved report and publication uncertainty.

Execution is **at least once** after lease expiry, not exactly once. Publication uses a platform/repository/change advisory lock and a stable owned-comment marker, updating an existing summary instead of blindly creating another. A remote API write and a database commit cannot form one transaction: if a response is lost, reconciliation checks the remote comment; unresolved ambiguity remains explicit. Kubernetes deployment, distributed inference limits and HA infrastructure are outside this local Compose setup.
