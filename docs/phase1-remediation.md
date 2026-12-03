# Phase 1 implementation report

December 2, 2026. Implements the five deterministic defects from the [technical audit](../reports/audit/2026-12-02/ai-pr-review-audit.html). Phase 1 changes are in the local working tree and are not deployed. Phase 2 is documented separately in the [Phase 2 implementation report](phase2-remediation.md).

## Before and after

| Defect | Before | Implemented behavior |
| --- | --- | --- |
| D02 Candidate recovery | An empty or partially omitted repair response could erase rejected claims and produce a complete zero-finding report. | Every parsed primary candidate receives a stable application ID. Repair output is reconciled against the original rejected IDs. Omitted, invalid, unknown-ID and ambiguous repairs preserve the originals with explicit outcomes. |
| D01 Model capabilities | Auxiliary roles forced named `low`, preventing complete service construction for boolean-thinking and non-thinking models. | Every factory-created local role resolves its requested thinking intent using `/api/show`. Captured fixtures cover construction of all roles for all eight installed models. |
| D04 Request fit and recovery | Planner measured change bytes while providers measured full requests; oversized dispatches became pending without adaptive splitting. Primary incomplete generation had no bounded recovery. | Composed wrappers expose request budgets including role instructions, schemas, output and recovery reserve. Planning uses that contract. A typed preflight refusal removes optional file contents, reduces batch size or bisects patches, within the existing batch limit. Incomplete generation has bounded same-provider recovery and explicit exhausted states. |
| D03 HTTP deadlines | Receiving headers could end timeout protection while body reads blocked. | Both adapters use an asynchronous bounded subscriber with a wall-clock deadline through the final byte. Timeout/interruption cancels the response and subscription. No separate blocking body-reader executor is created. |
| D05 Search scope | Excluded large text files could coexist with `complete=true`, allowing unsupported absence conclusions. | Legacy `complete` is conservative repository-wide coverage. Additive indexed-scope and exclusion diagnostics distinguish policy exclusions from an incomplete index. Missing legacy scope cannot establish absence; inconsistent completeness metadata is rejected. |

## Candidate lifecycle guarantee

**No candidate materialized from a parsed primary findings array can silently disappear during recovery.**

The application derives `candidateId` from canonical pinned input, the candidate's original slot and canonical original content. Repairing coordinates, evidence or prose does not replace that identity. IDs remain stable across retries; identical duplicate slots have separate identities and an explicit `duplicate` disposition.

The repair schema requires `candidateId`. Unknown or repeated repair IDs are rejected. For recorded responses from older fixtures, only a unique exact file/objective-claim match can resolve a missing ID to an existing original; ambiguous matches remain unresolved. This compatibility path does not invent a new candidate or guess by array order.

Reconciliation starts from the original rejected set, rather than treating the retry's returned array as the inventory. An empty response preserves every rejected candidate; a subset preserves omitted entries individually. The original candidate and validation detail remain available. Existing valid candidates continue to verification. A failure while validating required pinned evidence still withholds unsafe output and records the candidate's failure state.

Reports add:

- `candidateLifecycle`: original candidate, stable ID and final disposition.
- `candidateLifecycleSummary`: total, outcome counts and an `allAccountedFor` assertion.
- `candidateId` on unresolved/unanchored records and each batch's candidate identity list.

Dispositions include published, published-unverified, published-unanchored, refuted, withheld-unproven, duplicate, unresolved-repair, verification-failed, recovery-failed and invalid-response. An unfinished internal state is rejected during report annotation. Under `agreement`/`evidence`, unresolved repair causes partial coverage. Under the existing `recall` policy, the original claim remains in the unanchored summary instead of becoming an inline finding or a clean zero.

Invalid root responses with a readable candidate array also retain those candidates as `invalid-response`. Arbitrarily truncated/unparseable bytes cannot yield a trusted candidate inventory; those attempts retain their failure state and metrics and are subject only to bounded generation/JSON recovery. A successful regeneration is validated afresh. This guarantee concerns lifecycle accounting, not proof that a model discovers every real defect.

## Model compatibility and configuration

Captured capability fixtures are in `src/test/resources/fixtures/model-capabilities/installed-2026-12-02.json`. They contain non-secret thinking controls, family metadata and advertised native context lengths for GPT-OSS 20B, Qwen 3.5 9B/27B/35B, Qwen coder 30B, Qwen 3 14B and both Devstral 24B variants. No model inference is needed to run the construction tests.

Resolution rules:

- Advertised supported values are used directly.
- Named reasoning intent on a boolean-thinking model resolves to `true`; boolean `false` remains off. A boolean model cannot represent different named effort levels.
- GPT-OSS `false` resolves to its advertised `low`; `true` resolves to its advertised default. This is not a claim that GPT-OSS can disable reasoning.
- A non-thinking model resolves to `false`. Older runtimes advertising thinking without a values list retain explicit legacy controls.
- Unsupported advertised combinations are rejected. The runtime context is also checked against advertised model context capacity.

Provider metadata records requested and resolved thinking and whether the duplicate prompt schema is enabled. Primary, verifier, audit, lower-thinking retry, discovery, investigator and overview use compatible local controls. Existing same-model verification remains same-model verification; no independent discovery agent was introduced.

The Compose worker environment and `.env.example` expose the following settings. The private `.env` was not edited.

| Setting | Meaning |
| --- | --- |
| `OLLAMA_CONTEXT_LENGTH` | Existing change-planner capacity; default 16384. |
| `OLLAMA_RUNTIME_CONTEXT_LENGTH` | Shared local runner context across roles; default 32768. Direct service construction falls back to `CLEAN_AUDIT_CONTEXT_LENGTH` when the new setting is absent. Compose supplies the new setting explicitly. |
| `OLLAMA_MAX_OUTPUT_TOKENS`, `OPENAI_MAX_OUTPUT_TOKENS` | Configured model-policy ceilings, default 16384, validated in 128–16384. Local role budgets must also fit the selected runtime context and advertised native context. Lower these ceilings for a model with a smaller supported generation envelope. |
| `REVIEW_OUTPUT_TOKENS`, `VERIFIER_OUTPUT_TOKENS`, `CLEAN_AUDIT_OUTPUT_TOKENS` | Primary, verifier and clean-audit output caps. Supported application range is now 128–16384, subject to configured ceilings and request fit. Clean-audit output is explicit for either provider. |
| `OVERVIEW_OUTPUT_TOKENS`, `DISCOVERY_OUTPUT_TOKENS`, `INVESTIGATOR_OUTPUT_TOKENS` | Auxiliary caps; Compose defaults 4096, 4096 and 768. Investigator output obeys the same configured local ceiling. |
| `RECOVERY_OUTPUT_TOKENS` | Recovery cap; Compose example/default is 8192. Direct construction defaults to twice the role budget, capped by the model-policy ceiling. It never reduces a role's original cap. Values above the configured ceiling are errors. |
| `OVERVIEW_THINK`, `DISCOVERY_THINK`, `CLEAN_AUDIT_RETRY_THINK`, `INVESTIGATOR_THINK` | Role-specific thinking intent, resolved by capabilities. Existing primary/verifier/audit controls remain supported. |
| `OLLAMA_SCHEMA_IN_PROMPT` | Default false in service/Compose. The canonical native `format` schema remains mandatory; this controls only its redundant system-prompt copy. Direct legacy adapter construction retains the prompt copy unless disabled. |

Changing role caps or runtime context can require adjusting recovery caps. Configuration fails explicitly when output leaves insufficient input capacity. These are conservative application bounds and advertised context checks, not a claim that every model can reliably finish useful answers at its maximum allowance.

The removed clean-audit capacity comparison is replaced by the stronger composed request-fit calculation: actual audit instructions, schema and recovery reserve determine fit instead of a fixed arithmetic guess. The planner still uses conservative UTF-8 bytes as a token upper allowance, not an exact model tokenizer.

## Bounded generation and request recovery

`ReviewModel.inputBudget` is propagated through classification, audit, discovery, JSON retry and incomplete-generation wrappers. The stricter initial/recovery budget is used before dispatch. Provider adapters and the limiter reject oversized requests with `ReviewModel.RequestTooLarge`, a preflight error distinct from incomplete inference.

The engine first plans using the exact composed request profile. A later preflight refusal retries patches without optional head/base contents, reduces a multi-file batch, or bisects a single patch with the existing coordinate-preserving segmenter. It never truncates source lines or relaxes exact added-line evidence validation. A source line that cannot fit, repeated refusal or exhaustion of the existing batch/call/deadline limits remains explicit pending/partial coverage.

Primary and auxiliary incomplete generation can make one same-provider generation-recovery attempt with the configured larger allowance. Existing audit adaptation and verifier fallback remain bounded and now reserve their recovery budgets. JSON-object retry, candidate repair and scoped decision retry remain separately bounded. Their combined attempts all pass through the existing shared call/deadline limiter; recovery does not retry HTTP failures arbitrarily or enable external inference.

For OpenAI, usage and reservations remain journaled even on incomplete or failed attempts, including recovery clients. For Ollama, observed incomplete-generation token/load metrics remain in attempt records. Remaining unknown usage is labeled unknown rather than invented. Neither adapter parses separated reasoning as final JSON.

## HTTP and MCP contract effects

`BoundedHttp` limits a response to 256000 bytes and enforces elapsed time through full consumption. It cancels both the exchange future and body subscription on completion, failure, interruption or deadline expiry. Ollama metadata calls also use the remaining review deadline. The worker's existing shared model-call accounting is retained. Repository retrieval and publication continue to have their existing separate bounds; `REVIEW_TOTAL_SECONDS` is not a newly introduced whole-transaction deadline.

The existing MCP tool names, input schemas, catalog identities and pinned SHA/integrity checks are preserved. Search results add a `scope` object:

```json
{
  "indexedScopeComplete": true,
  "excludedFileCount": 1,
  "excludedFiles": [{"file": "src/large.ts", "reason": "file-size-limit"}],
  "exclusionsTruncated": false
}
```

The existing `complete` flag is false when repository files were excluded. Reasons include file-size-limit, search-policy, index-budget, binary-content, invalid-utf8 and blob-unavailable-or-invalid. Diagnostics list at most 100 exclusions with a total and truncation flag. Existing snippet and envelope limits still apply. Scope inconsistencies cannot assert complete coverage. Responses from older servers that omit scope remain readable, but their completeness is downgraded for absence reasoning.

Model-facing lookup context exposes repository completeness and the indexed scope/exclusions. Integrity checks for indexed blobs, exact pinned excerpts and candidate evidence are retained. In the Phase 1 implementation, no retrieval-before-discovery stage was added; Phase 2 adds bounded changed-file context preparation, as documented in the [Phase 2 report](phase2-remediation.md).

## Test execution and evidence

Initial defect regressions were written and run against unfixed production source. The red run recorded six failing cases covering D01–D05; the all-eight fixture construction case is an additional D01 regression. The first green run passed all six. Later boundary tests were also observed red before their fixes.

| Execution | Result and resolution |
| --- | --- |
| Initial audit regression red | 6 tests: 4 assertion failures and 2 capability-construction errors, as expected. An earlier test-edit compilation mistake was corrected before this red baseline. |
| First green regressions | 6 passed. |
| First broader suite | 231 tests; 2 failures and 9 database skips. Preserved the original coordinate-repair diagnostic instead of replacing it with generic text; corrected synthetic thinking metadata so audit adaptation tests describe an actual thinking model. |
| Affected provider/verifier/service run | 66 passed, no failures/errors/skips. |
| First isolated-database full run | 240 tests; 231 passed and 9 database setup errors. The repository intentionally reads passwords from mounted files; the test harness initially supplied an environment value. Corrected the harness to mount a disposable test password file. No production credentials or database were used. |
| Isolated PostgreSQL rerun | 9 passed, no skips. |
| First packaging attempt | Offline Maven cache lacked the packaging plugin; no tests ran in that attempt. Build dependencies were fetched separately, without app secrets or model execution. |
| First complete offline verify | 242 passed, no failures/errors/skips; JAR packaging succeeded. |
| Final boundary red | Investigator cap and inconsistent exclusion metadata both failed their new assertions before the boundary fixes. |
| Final offline verify | **244 tests passed across 39 suites; 0 failures, 0 errors, 0 skips.** Includes all 9 PostgreSQL tests. Maven verification, JAR packaging and dependency assembly succeeded. |
| Configuration and diff checks | `docker compose config --quiet` and `git diff --check` passed. |

Evidence is local and ignored by Git: `reports/phase1/red/`, `red.log`, `green/`, `green-first.log`, `suite-first/`, `targeted/`, `full/`, `db/`, `verify-242.log`, `boundary-red/`, `final/`, `final.log` and `test-results.json`. Maven XML records every suite/case. Build-dependency retrieval has a separate log. All model/provider interactions during tests use loopback fixtures. Final tests use an internal Docker network and a disposable PostgreSQL instance, without application secrets or external inference connectivity.

Coverage includes empty/subset/unknown-ID repair, duplicates and invalid roots, all-eight capability construction, advertised context rejection, schema-copy accounting, initial and dynamically refused request segmentation, impossible source lines, bounded repeated incompleteness, deadline expiration after headers, slow drip, body overflow, interruption and successful next requests, legacy search responses, excluded-file reasons, pinned integrity, existing platform/MCP contracts and real PostgreSQL queue behavior.

## Changed file inventory

Production files:

- `src/main/java/com/prreview/agent/provider/OllamaModelClient.java`
- `src/main/java/com/prreview/agent/provider/OpenAiModelClient.java`
- `src/main/java/com/prreview/agent/service/CandidateContext.java`
- `src/main/java/com/prreview/agent/service/CandidateVerifier.java`
- `src/main/java/com/prreview/agent/service/CleanReviewAuditor.java`
- `src/main/java/com/prreview/agent/service/DiscoveryReviewer.java`
- `src/main/java/com/prreview/agent/service/GenerationRecoveryModel.java` (new)
- `src/main/java/com/prreview/agent/service/ReviewEngine.java`
- `src/main/java/com/prreview/agent/service/ReviewService.java`
- `src/main/java/com/prreview/common/json/BoundedHttp.java` (new)
- `src/main/java/com/prreview/domain/model/PinnedTreeMatches.java`
- `src/main/java/com/prreview/domain/port/ReviewModel.java`
- `src/main/java/com/prreview/platform/github/client/GitHubChangeSource.java`

Tests and fixtures:

- `src/test/java/com/prreview/agent/provider/OllamaModelClientTest.java`
- `src/test/java/com/prreview/agent/provider/OpenAiModelClientTest.java`
- `src/test/java/com/prreview/agent/service/CandidateVerifierTest.java`
- `src/test/java/com/prreview/agent/service/ReviewServiceTest.java`
- `src/test/java/com/prreview/agent/service/PhaseOneRegressionTest.java` (new)
- `src/test/java/com/prreview/agent/service/RequestRecoveryTest.java` (new)
- `src/test/java/com/prreview/common/json/BoundedHttpTest.java` (new)
- `src/test/java/com/prreview/platform/github/client/GitHubExcerptTest.java`
- `src/test/resources/fixtures/model-capabilities/installed-2026-12-02.json` (new)

Documentation/configuration: `.env.example`, `compose.yaml`, `README.md`, `architecture.md`, and this report. No database migration, webhook/admission change, publication gate change or platform integration replacement was made.

## Preservation and remaining limitations

The owner's existing Compose additions for q8_0, server context and GPU device reservation are preserved. The private `.env` is unchanged. Hash checks confirm all eight benchmark response files remain identical to the audit evidence; the benchmark CSV is preserved too. The original Compose patch and preservation checks are saved under `reports/phase1/`.

The running application image remains `review-20261130.5`. No live PR comment was published, no paid inference was triggered, and no changed application image was deployed or built for deployment. Maven's verification JAR was built only inside the disposable test container. The temporary database and its isolated network were removed after verification.

Remaining limits:

- Semantic model accuracy, true/false finding rates and hardware capacity were not benchmarked anew. Captured capability fixtures establish request compatibility, not quality.
- The existing primary/audit/context/verification ordering remained at Phase 1. Phase 2 adds pre-discovery context preparation and phase-separated verified-mode scheduling; independent discovery agents are not introduced.
- Phase 1 did not represent deletion-side findings. Phase 2 adds explicit base-side anchors, while semantic counter-evidence quality, broader dependency analysis and classification-gate tradeoffs remain for separate evaluation.
- Future candidate-dependent verification context can still be too large or unavailable. Such cases retain explicit failure/unverified/partial outcomes according to the selected policy; they are not forced into success.
- Conservative byte budgeting and reserving recovery space can reduce useful input capacity. It deliberately favors dispatch reliability over unmeasured tokenizer estimates.
- Thinking can still exhaust any finite generation cap. Recovery is bounded; cap exhaustion and deadline/call limits remain visible. A complete report does not prove bug-free code.
- Search exclusions and diagnostic truncation limit absence conclusions. Existing response-envelope limits can still reject oversized diagnostics explicitly.
- Application output ceilings and native context metadata do not establish an undocumented provider-specific maximum answer length. Configure smaller model-policy ceilings when needed and evaluate real inference separately.

Phase 1 establishes deterministic accounting and request handling. Phase 2 adds bounded context preparation, semantic grouping, phase-separated verified-mode scheduling and base-side deletion evidence; see the [Phase 2 report](phase2-remediation.md). Semantic quality and the requested quality thresholds still require separate local-inference evaluation.
