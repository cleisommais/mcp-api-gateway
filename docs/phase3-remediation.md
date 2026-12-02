# Phase 3 — Real pull request evaluation

Status: **partial**. Capture, wiring validation, regression validation, Stage A and Stage B ran. Stages C–E, the full reference inventory and the cross-repository inspection did **not** run. No claim is made that any local model can replace Copilot review.

## Corpus (read-only, pinned)

| PR | Base | Head | Files | +/− |
| --- | --- | --- | ---: | --- |
| management-massage-ui#14 | `20477821…` | `1595ae75…` | 33 | +1598/−31 |
| management-massage-service#14 | `dad32ac7…` | `6059f7bb…` | 14 | +1429/−5 |
| management-massage-api-gateway#14 | `bd657b76…` | `c9d86b1f…` | 15 | +575/−34 |

All three matched the observed SHAs. Captures (GET only) live in the ignored `reports/phase3/captured-prs/`. Limits: seven UI PNG screenshots have no patch; files over 128 KB (for example `contracts/openapi.json`) and binaries were not retrieved. None of the PRs has historical Copilot, human or agent review comments, so no historical evidence exists.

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
