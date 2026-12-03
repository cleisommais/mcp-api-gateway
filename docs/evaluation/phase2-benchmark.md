# Phase 2 local quality benchmark

This is a small, deterministic, Java-only smoke corpus for local inference experiments. Its gold identities and causal oracles are in [`fixtures/phase2/manifest.json`](../../fixtures/phase2/manifest.json). Tuning cases cover a single-file boundary defect, a new two-file unit mismatch, and a clean control. The deletion-only authorization case is held out until a profile is selected. The corpus does not yet test the TypeScript/JavaScript relationship heuristics or API/config/SQL retrieval. These few cases are useful for checking the evaluation workflow, not for estimating general precision or recall.

## Run a fixture without publication

`ReviewReplay` reads only the captured `pr.json`, `files.json`, `base/` and `head/` files. It does not contact a repository host or publish comments. Keep external inference disabled; the only inference endpoint should be the local Ollama service.

From Windows PowerShell at the repository root, build the local classes and runtime dependencies:

```powershell
$repo = (Get-Location).Path
docker run --rm -v "${repo}:/workspace" -v mcp-review-m2:/root/.m2 -w /workspace `
  maven:3.9.11-eclipse-temurin-21 mvn -q -o -DskipTests package
```

Run each tuning fixture against the host's Ollama endpoint. Use one profile at a time; the examples below are a primary-only Qwen3.5 run. Change the model/role variables to compare profiles, but do not change fixture inputs or budgets within a paired comparison.

```powershell
$repo = (Get-Location).Path
docker run --rm --add-host host.docker.internal:host-gateway `
  -e MODEL_PROVIDER=ollama `
  -e OLLAMA_BASE_URL=http://host.docker.internal:11435 `
  -e OLLAMA_MODEL=qwen3.5:35b `
  -e OLLAMA_THINK=medium `
  -e REVIEW_MODE=single `
  -e EXTERNAL_INFERENCE_ENABLED=false `
  -v "${repo}:/workspace" -w /workspace `
  maven:3.9.11-eclipse-temurin-21 java `
  -cp "target/classes:target/lib/*" com.prreview.tools.ReviewReplay `
  /workspace/fixtures/phase2/single-array-boundary `
  /workspace/reports/phase2/single-array-boundary.json
```

Repeat with `cross-file-price-units` and `clean-positive-count`. Run `deleted-authorization-check` only as the holdout evaluation after tuning is complete. Keep the fixture files, pinned IDs, model digests, role settings, context/output limits, and each raw report with the result. Repeat stochastic model arms at least three times and randomize arm order. Record warm/cold residency separately; do not treat short-prompt tokens/second as a quality ranking.

## Initial local model profiles

These are controlled starting profiles, not quality recommendations. Use a distinct primary and verifier only for verified arms. The existing GPT-OSS profile is the baseline. All settings use local Ollama; there is no paid-provider fallback.

| Arm | `REVIEW_MODE` | `OLLAMA_MODEL` / `OLLAMA_THINK` | `VERIFIER_MODEL` / `VERIFIER_THINK` |
| --- | --- | --- | --- |
| A: primary Qwen3.5 35B + verifier GPT-OSS 20B | `verified` | `qwen3.5:35b` / `medium` | `gpt-oss:20b` / `low` |
| B: primary Qwen3-Coder 30B + verifier GPT-OSS 20B | `verified` | `qwen3-coder:30b` / `medium` | `gpt-oss:20b` / `low` |
| C: primary GPT-OSS 20B + verifier Qwen3.5 35B | `verified` | `gpt-oss:20b` / `low` | `qwen3.5:35b` / `medium` |
| D: primary-only Qwen3.5 35B | `single` | `qwen3.5:35b` / `medium` | Unused |
| E: primary-only Qwen3-Coder 30B | `single` | `qwen3-coder:30b` / `medium` | Unused |
| Baseline: existing GPT-OSS 20B | `single` or frozen current mode | `gpt-oss:20b` / `low` | Use the same verifier settings as the recorded baseline |

Set `MODEL_PROVIDER=ollama`, `VERIFIER_PROVIDER=ollama`, `EXTERNAL_INFERENCE_ENABLED=false`, the primary and verifier output ceilings, and the same planner/runtime context, recovery allowance, batch and timeout limits for every arm. `REVIEW_DISCOVERY_PASS=false` isolates the primary/verifier comparison; evaluate independent discovery as a separate arm rather than silently adding calls to all profiles. Set the thinking controls supported by the model's `/api/show` metadata; reject a profile if the configured control is not advertised. Do not copy all rows into `.env`: activate one row at a time and preserve the resolved runtime/model metadata with each result. None is declared a quality winner.

An initial fixed application envelope for a paired comparison is: `OLLAMA_CONTEXT_LENGTH=16384`, `OLLAMA_RUNTIME_CONTEXT_LENGTH=32768`, `REVIEW_OUTPUT_TOKENS=4096`, `VERIFIER_OUTPUT_TOKENS=4096`, `CLEAN_AUDIT_OUTPUT_TOKENS=4096`, `RECOVERY_OUTPUT_TOKENS=8192`, `REVIEW_TIMEOUT_SECONDS=240`, `REVIEW_TOTAL_SECONDS=3600`, `REVIEW_MAX_BATCHES=100`, and `REVIEW_MAX_MODEL_CALLS=300`. Provider request-fit checks may reduce useful input to make room for instructions/schema/output/recovery. These are bounded application settings, not proof that each model will successfully use the entire context/output allowance. Keep them identical for the compared roles, record estimated and observed usage separately, and report any truncation or exhaustion.

## Causal adjudication and scoring

Machine-generated wording and exact line locations are not gold labels. A reviewer must map each candidate to a stable `defectId` only when its trigger, execution path and effect match the manifest oracle. Assign no defect ID to a false allegation. Keep primary and independent-discovery proposals distinct; preserve each stable `candidateId`, verifier outcome, final outcome, and failed/unresolved lifecycle state. Record an explicit outcome for every eligible segment, including `pending` and `partial`.

The test-scope `GoldBenchmarkCli` scores an adjudicated JSON document. Each `cases` row contains:

```json
{
  "caseId": "single-array-boundary",
  "partition": "tuning",
  "expectedDefectIds": ["ARRAY-BOUNDARY-1"],
  "eligibleSegmentIds": ["segment-1"],
  "segments": [{"segmentId": "segment-1", "outcome": "analyzed"}],
  "eligibleDependencyIds": ["caller-to-change"],
  "dependencies": [{"dependencyId": "caller-to-change", "outcome": "confirmed"}],
  "candidates": [{
    "candidateId": "stable-id-from-report",
    "defectId": "ARRAY-BOUNDARY-1",
    "stage": "primary",
    "outcome": "published",
    "verificationOutcome": "supported"
  }],
  "lifecycleComplete": true,
  "accountedCandidateCount": 1,
  "stageCompletion": {
    "primaryDiscovery": "complete",
    "independentDiscovery": "disabled",
    "verification": "complete",
    "publication": "complete"
  },
  "limitations": {
    "generationTruncated": false,
    "contextLimited": false,
    "retrievalLimited": false,
    "deadlineExhausted": false,
    "callBudgetExhausted": false
  },
  "resources": {
    "modelCalls": 2, "estimatedInputTokens": 1500,
    "observedInputTokens": 1200, "observedGeneratedTokens": 300,
    "modelLoads": 1, "modelSwitches": 0, "retrievals": 2,
    "cacheHits": 1, "cacheMisses": 1
  }
}
```

Use `falsePositiveId` to group semantically duplicate false allegations; duplicate gold defect IDs are deduplicated by identity. Required resource measurements must be supplied rather than silently defaulted to zero. `stageCompletion` and `limitations` preserve disabled/failed stages and constraints separately from discovery quality.

For each partition, score the adjudicated input after the deterministic suite has compiled the tools:

```powershell
docker run --rm -v "${repo}:/workspace" -w /workspace `
  maven:3.9.11-eclipse-temurin-21 java `
  -cp "target/test-classes:target/classes:target/lib/*" `
  com.prreview.tools.evaluation.GoldBenchmarkCli `
  /workspace/reports/phase2/adjudication.json tuning
```

The scorer reports primary recall, independent-discovery marginal recall, published recall, precision, false positives/negatives, verifier retention/suppression, segment and semantic-dependency accounting, stage completion, limitations, and estimated/observed resource totals. A zero denominator is `null`, not a fabricated zero score. An incomplete candidate lifecycle remains visible in the output. Adjudication is an explicit human step; the scorer does not infer semantic correctness from mock responses, wording similarity, or fixture proximity.

## Interpretation and safety

Keep tuning and holdout results separate. Do not select settings using the holdout cases. Report denominators, per-case outcomes, failures, retries, model switches, retrieval/caching, and uncertainty. The requested quality thresholds (published recall 85%, HIGH/CRITICAL recall 90%, precision 75%, verifier true-candidate retention 95%) are evaluation targets only; this smoke corpus is too small to establish them.

No phase-2 image is deployed by these commands. Roll back by restoring the previously pinned `APP_IMAGE_TAG` and recreating only the worker/API services as appropriate; preserve the PostgreSQL volume and reports. Do not run `docker compose down -v`. Since this workflow is an offline replay, there are no live comments to roll back.
