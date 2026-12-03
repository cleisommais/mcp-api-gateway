# Phase 3 — Real pull request evaluation

Status: **candidate accounting and local capture integrity have focused regressions; historical semantic evaluation and context-budget validation remain incomplete**. R1 and R5 corrections, replay snapshot binding, offline-search scope, context preloading and separate token/byte telemetry have regression coverage. No claim is made that any local model can replace Copilot review.

## Implemented R1-R5 corrections

- **R1:** trusted `baseSha` metadata is accepted only for validated deleted-line findings and only when it matches the pinned base SHA. Head-side and mismatched SHA metadata remains rejected.
- **R2:** frozen replay preserves original candidate fields and provenance, assigns candidates by pinned side-specific line/evidence, and reconciles unmatched candidates through model decorators. Historical proposals without original claims or classifications are explicitly incomplete, not semantically verified.
- **R3:** fixture replay validates repository, PR number and base/head identity against `capture-manifest.json` when present, validates diff totals and changed-file count, and distinguishes complete replay from filtered subsets.
- **R4:** offline tree search reports excluded files, oversized/unsupported/undecodable content and incomplete scope. Empty results are no longer repository-wide absence proofs when exclusions exist.
- **R5:** line-label evidence is normalized to the exact pinned line before verifier/context handoff, while the original model quotation is retained separately as `originalEvidence`.

The earlier Compose verification passed 277 tests, including all nine PostgreSQL integration tests. The latest corrective run passed 294 tests with no failures, errors or skips, using an isolated ephemeral PostgreSQL and the actual Stage B corpus; see `reports/phase3/behavior-context-corrective/clean-control/maven-verify.log`. The frozen inventory v1 and its original source remain preserved.

## Exact corrective status

| Requirement | Expected | Actual | Evidence | Status |
| R1 deletion retention | Correct | Matching pinned base SHA and deleted-line evidence publish through final typed findings; mismatched/head-side metadata is rejected | `ReviewEngineTest.acceptsDeletedEvidenceOnly...`, `CandidateVerifierTest.preservesValidatedBaseEvidence...` | Correct |
| R2 candidate accounting | 38/38 | Actual Stage B reports: 38 distinct identities accounted for through `ReviewService`; 23 retain claims, 15 do not, and all 38 lack original classifications | `Phase2FixtureReplayTest.realHistoricalCorpusThroughService` | Lifecycle accounted; semantic evaluation incomplete |
| Duplicate candidate deliveries | 0 | Assigned, duplicate, invalid and unmatched proposals have distinct terminal outcomes through both service schedules | `Phase2FixtureReplayTest.completeServiceAccountsForAssignedDuplicateInvalidAndUnmatchedCandidates` | Regression passes |
| Silently omitted candidates | 0 | All 38 historical identities are present in the service lifecycle; 18 have an observed changed-line evidence mismatch under the recorded/default head side | Real corpus regression | None in this corpus; not a universal proof |
| R3 snapshot integrity | Enforced | Separate local SHA256 baselines cover the capture files and supplemental contracts; missing, altered and extra files fail without rewriting either manifest | `Phase2FixtureReplayTest.captureValidationRejectsDeletedFilesWithoutRewritingReference` | Local integrity only; historical Git authenticity unverified |
| R4 search completeness | Accurate | Captured omitted/oversized/unsupported/null-byte files are recorded in search scope; incomplete scope disables repository-wide completeness | `FixtureChangeSource.searchTreeAtCommit`, `PinnedTreeMatches.SearchScope` | Correct |
| R5 normalized evidence retention | Correct | Supported labelled evidence is normalized to the pinned line; original evidence remains provenance in the verifier envelope and is absent from the final typed `Finding` | `CandidateVerifierTest.propagatesNormalizedEvidenceAndPreservesOriginalQuotation` | Correct |
| Initial input allowance | 23552 tokens | Runtime context - initial output - 1024 yields 23552; the identified GPT-OSS model uses O200K and a fixed template allowance, while unsupported models use byte fallback | `ReviewEngine.requestFits`, `OllamaModelClient.inputBudget` | Arithmetic verified; general admission safety not established |
| Recovery input allowance | 19456 tokens | Runtime context - recovery output - 1024 yields 19456; recovery is independently admitted or triggers replanning | `GenerationRecoveryModel`, `RequestRecoveryTest` | Arithmetic and replanning tested; general admission safety not established |
| Representative observed input | 20000–23000 tokens when feasible | GPT-OSS observed 19,580 tokens with eight pinned dependencies versus 9,652 without; the large schema was omitted. The earlier 16,386 figure lacks preserved raw evidence | `reports/phase3/behavior-context-corrective/measurement.json` and raw requests/responses | Useful capacity demonstrated; target not reached |
| Silent truncation | 0 | Oversized patches remain pending in deterministic tests; the four expanded comparison calls and the verifier replay have saved `truncated = 0` diagnostics | `ReviewEngineTest.disclosesTruncation...`, `reports/phase3/behavior-context-corrective/f38-provider.log` | None observed in these calls; general guarantee unproven |
| Hardcoded runtime budget metadata | 0 | Runtime/recovery metadata is derived from the effective engine/runtime and role output settings | `ReviewEngine.contextBudget`, `ReviewService.recoveryOutputTokens` | Correct |
| Weakened safety assertions | 0 | Failure/unfinished-tail and oversized-patch assertions were restored with large fixtures | `ReviewEngineTest` | Correct |
| PostgreSQL tests skipped | 0 | Latest verification: 294 tests, 0 failures, 0 errors, 0 skipped; PostgreSQL suite: 9 tests executed | `reports/phase3/behavior-context-corrective/clean-control/maven-verify.log`, PostgreSQL Surefire XML | Correct |

## Corpus (read-only, pinned)

| PR | Base | Head | Files | +/− |
| --- | --- | --- | ---: | --- |
| management-massage-ui#14 | `20477821…` | `1595ae75…` | 33 | +1598/−31 |
| management-massage-service#14 | `dad32ac7…` | `6059f7bb…` | 14 | +1429/−5 |
| management-massage-api-gateway#14 | `bd657b76…` | `c9d86b1f…` | 15 | +575/−34 |

All three matched the observed SHAs. Captures (GET only) live in the ignored `reports/phase3/captured-prs/`. Limits: seven UI PNG screenshots have no patch; files over 128 KB (for example `contracts/openapi.json`) and binaries were not retrieved. None of the PRs has historical Copilot, human or agent review comments, so no historical evidence exists.

Each existing capture now has a separately initialized `capture-integrity-v1.json`. The inventory includes every capture file and the matching `reports/phase3/supplemental/<capture>/` files; any added, missing or modified file is rejected. Initialization is explicit via `ReviewReplay --initialize-integrity <fixtureDir>` and refuses to replace an existing baseline. `ReviewReplay --validate-integrity <fixtureDir>` only reads the reference. Legacy fixtures without a capture manifest remain accepted outside the protected `captured-prs` directory; they are not integrity-verified. These local hashes establish integrity from initialization onward, not historical Git object authenticity.

The measured request used `gpt-oss:20b` (digest `a0b38d0b19f7c5dd3589e5e6598edfed41c81969d73f9e4774011c1328e9dad8`), a 32,768-token runtime and planner, 8,192 output tokens and a 1,024 margin. Its 35,675 serialized bytes were estimated as 11,892 tokens and Ollama reported 8,555 prompt tokens with `done_reason=stop`; the actual input plus output reservation and margin was 17,771. The proxy saved the unmodified request and response, their hashes, provider log and report in the measurement directory above. Only three related changed files were selected; the intentionally one-call limit prevented the clean audit and overview, so coverage is partial. No conclusion about semantic quality or a universal safe estimator follows.

A separate new frozen corpus was generated from the corrected verified-mode primary pipeline on `fixtures/phase2/single-array-boundary`: `reports/phase3/new-frozen-fixture/review.json` contains one primary proposal with its original claim and classifications; the raw primary request and response are alongside it. The one-call limit prevented semantic verification, so this is not a verifier-effectiveness result and must not be mixed with Stage B.

The former three-byte estimate undercounted a measured dense-source prompt: 4,161 estimated versus 4,881 provider tokens. The pinned GPT-OSS profile now uses O200K counts for the messages and schema plus 512 tokens, while the fallback for other models counts serialized bytes and template allowance. Small raw samples covering TypeScript, Java, SQL, HTML, JSON, OpenAPI and Unicode are retained in `reports/phase3/estimator-validation-corrective/`; these finite measurements do not prove a universal upper bound. Relative imports and Angular templates can now supply bounded unchanged pinned-head context, with exclusions in `contextUse`; the implementation does not yet discover arbitrary callers or Java dependencies.

The controlled `catalog-api.ts` comparison in `reports/phase3/behavior-context-corrective/measurement.json` used the same pinned change and settings within each model. GPT-OSS low observed 1,806 tokens without dependencies and 7,846 with three dependencies; Qwen3.5 35B without thinking observed 1,829 and 4,797 with two dependencies. The Qwen byte fallback omitted the contract operations, and neither request included the large schema or the authentication caller. Both models completed generation but missed the reference defect in both arms. GPT-OSS proposed an unrelated allegation in both arms; the corrected run rejected its mismatched changed-line evidence. The baseline arms are raw provider calls, not complete service runs. Saved provider logs show `truncated = 0` for these calls; this is not a general guarantee.

An earlier two-file run used the byte fallback for a different GPT-OSS manifest and admitted no optional dependencies. Its manifest digest `f38aa0c53da5f8c49d08c43a99df24ff53167fe68e24664a7777288e7656fdfe` was subsequently pinned to the same GGUF and template as the original validated digest; eight saved measurements matched the previous token counts (`reports/phase3/estimator-f38/`). This is model- and runtime-specific evidence, not a universal estimator guarantee.

On the same expanded two-file unit, GPT-OSS low observed 9,652 tokens without dependencies and 19,580 with eight relevant pinned dependencies, estimated at 20,197; its actual input plus initial output and margin was 28,796 of 32,768. Qwen3.5 without thinking observed 3,859 and 5,371 tokens, admitting only one dependency under its byte fallback. Both models completed both calls without provider-reported truncation and missed the reference defect in both arms. The large schema and some Qwen dependencies were excluded by budget; the baseline arms are raw provider calls, not complete service runs. Requests, responses, digests, exclusions and provider diagnostics are recorded in `reports/phase3/behavior-context-corrective/measurement.json`. No semantic improvement or 20,000–23,000-token target is established.

A separate diagnostic sent the same GPT-OSS enriched input with an additional generic instruction to trace arguments across supplied dependencies; it contained no reference label or defect explanation. Ollama reported 19,634 input tokens and no truncation, but again returned no findings. Because the prompt changed, this is not part of the controlled context comparison; it did not justify a production prompt change.

The original array fixture's diff incorrectly identified line 2 although the pinned loop is at line 5, so the verifier correctly refused its context. A regression now checks the diff against both pinned files, and the fixture coordinates were corrected. A separate regenerated primary proposal reached the verifier, which supported the claim but classified it differently from the primary; the agreement gate withheld it. The report remains partial because the two-call experiment did not run overview synthesis. This single genuine proposal contains no false allegation and does not establish verifier effectiveness.

A separate newly frozen Qwen proposal initially failed before inference because optional primary dependencies consumed the verifier budget. The verifier now removes optional primary content in stages and records `primaryContextOmissions`, without dropping patches or candidate evidence. The replay reached the verifier with 7,101 observed tokens and preserved the candidate identity; Qwen supported the allegation and the agreement gate retained it. The allegation's semantic truth is independently unestablished, so this is not evidence that the verifier reliably distinguishes genuine defects from false allegations.

The `clean-positive-count` fixture also had incorrect insertion coordinates; a regression now checks the full insertion against both pinned files. After correcting the coordinates, GPT-OSS low and Qwen3.5 without thinking each returned zero primary candidates on that clean control. The one-call limit prevented the required clean audits, so both full reviews remained partial. Raw requests, responses, provider diagnostics and hashes are in `reports/phase3/behavior-context-corrective/clean-control/measurement.json`. No false allegation was generated, and verifier performance on false allegations remains unmeasured.

## Phase 2 wiring findings

- `REVIEW_EXECUTION_MODE` was never forwarded by Compose; fixed in `compose.yaml`.
- `REVIEW_FILES_PER_BATCH=1` (default) disables semantic grouping. Experiments used `4`; the default is unchanged pending evidence. With 4, `batchRelationships` were populated (4 groups on the gateway PR).
- `REVIEW_TOTAL_SECONDS` is capped at 7200 (10800 is rejected). Request deadline 600 s is valid. Both were held constant.
- Clean audit cannot be disabled; its thinking was matched to the primary setting.
- Frozen-candidate replay (`REPLAY_FROZEN_REPORT`) requires one file per batch.

## Deterministic validation

Full `mvn verify` with a disposable PostgreSQL 17: 270 run, 0 failures, 0 errors, **0 skipped** (9/9 PostgreSQL tests ran). After the change below, `mvn test` passes.

## Envelope

Ollama, `single` mode, phase-separated, gate `recall`, discovery off, planner context 16384, runtime 32768, review/audit/overview output 4096, recovery 12288 (the 8192 suggested was raised for this run), schema-in-prompt false, files per batch 4. Runner: `reports/phase3/Run-Replay.ps1`. Same settings for every arm.

## Stage A — smoke (Phase 2 tuning fixtures)

| Model (think) | single-array-boundary | cross-file-price-units | clean-positive-count |
| --- | --- | --- | --- |
| gpt-oss:20b (low) | found | found | partial (overview "Invalid change bullet") |
| qwen3.5:35b (false) | found | found | clean |
| qwen3-coder:30b (false) | partial, missed | missed | clean |

Single runs, no repeats.

## Stage B — raw primary discovery on the real PRs (single run per arm)

| PR | Arm | Status | Accepted | Rejected by evidence check | Inference s |
| --- | --- | --- | ---: | ---: | ---: |
| gateway | gpt-oss low | partial | 1 | 1 | 105 |
| gateway | qwen3.5 false | partial | 2 | 2 | 120 |
| gateway | coder false | partial | 2 | 2 | 113 |
| service | gpt-oss low | partial | 1 | 5 | 117 |
| service | qwen3.5 false | partial | 1 | 6 | 501 |
| service | coder false | complete | 0 | 0 | 144 |
| ui | gpt-oss low | partial | 1 | 5 | 162 |
| ui | qwen3.5 false | partial | 6 | 1 | 234 |
| ui | coder false | partial | 1 | 1 | 179 |

Partial status came from batches that contained rejected model output, not from timeouts or truncation.

## Adjudication (Codex-assisted static, not human)

This was **post hoc**: it was performed after seeing model output, so it is not a frozen-before-comparison inventory. I checked the accepted candidates against the pinned source:

- UI `messageFor` missing (gpt-oss): false, defined at `admin-calendar.ts:169`.
- Service `secure-server.ts:760` syntax error (gpt-oss): false, the `if` is well formed.
- Service `parseCursor` for ids (qwen3.5): false as a defect; it validates a UUID. At most a naming smell.
- UI calendar catch not clearing on pagination (qwen3.5): intended behavior.
- UI `main button` selector: uses optional chaining; no defect shown.
- Gateway keycloak test duplication (gpt-oss): the test asserts idempotence; false.
- Gateway zero-duration availability window (qwen3.5): intentional validation; false.
- README scope wording (coder): documentation-only; unresolved, not counted as a defect.

Result: of the accepted candidates examined (17 total across the arms, a few unexamined low-value CSS and documentation items), **none was confirmed as a real defect**. Confirmed reference defects: 0. Consequently **recall is undefined** (no confirmed reference), and I did not perform an independent systematic inspection of the 62 changed files, so these PRs may still contain defects. Rankings between models are therefore not supported by this data. Observation only: on the Stage A fixtures qwen3.5 and gpt-oss found both seeded bugs and qwen3-coder found neither.

## Confirmed improvement

**Reproduced failure:** models quote evidence with line labels (`1195: …`, `Line 27: …`). `ReviewEngine.validateFinding` demanded an exact line match and rejected such candidates, which marks the batch partial and could discard a valid finding. Four of the sampled rejected Stage B candidates used such labels (the others failed for other reasons).
**Fix:** `ReviewEngine.evidenceMatches` accepts labelled quotations only when a label equals the cited line and the remainder equals the pinned line; stored evidence is the pinned line. Regression test: `ReviewEngineTest.acceptsLineNumberLabelledEvidenceOnlyWhenItNamesTheCitedLine`. This was not re-measured with real inference, so its effect on recall is unproven.

## Not done

Stage C (reasoning), Stage D (verifier comparison), Stage E (finalists ×3), the cross-repository inspection, further retrieval improvements, and repeat runs. Hardware metrics beyond tokens and inference time were not collected. Results are in-sample for any tuning against these PRs.

## Rollback

Revert `compose.yaml` (`REVIEW_EXECUTION_MODE` line) and `ReviewEngine.evidenceMatches`; no data migration is involved.
